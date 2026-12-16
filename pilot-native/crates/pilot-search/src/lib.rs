use globset::{GlobBuilder, GlobSet, GlobSetBuilder};
use grep_regex::RegexMatcherBuilder;
use grep_searcher::{BinaryDetection, Searcher, SearcherBuilder, Sink, SinkContext, SinkMatch};
use ignore::gitignore::{Gitignore, GitignoreBuilder};
use ignore::{WalkBuilder, WalkState};
use serde::{Deserialize, Serialize};
use std::collections::HashSet;
use std::io;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::UNIX_EPOCH;

const MAX_FILE_BYTES: u64 = 1024 * 1024;
const MAX_IDE_FILE_BYTES: usize = 512 * 1024;
const IDE_PER_FILE_LIMIT: usize = 40;
const BINARY_PROBE_BYTES: usize = 8192;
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
    raw_workspace_root: PathBuf,
    workspace_root: PathBuf,
    /// Ignore matchers along the ancestor chain from `workspace_root` down to `search_root` (deepest last).
    ancestor_matchers: Vec<(PathBuf, Gitignore)>,
}

fn canonicalize_parent_keep_leaf(path: &Path) -> PathBuf {
    if let (Some(parent), Some(name)) = (path.parent(), path.file_name()) {
        if !parent.as_os_str().is_empty() {
            if let Ok(parent_canon) = std::fs::canonicalize(parent) {
                return parent_canon.join(name);
            }
        }
    }
    path.to_path_buf()
}

/// Maps `path` into `ws_canon` without following a leaf symlink when the path itself sits under the workspace.
fn map_into_workspace(ws_raw: &Path, ws_canon: &Path, path: &Path) -> Option<PathBuf> {
    if let Ok(rel) = path.strip_prefix(ws_canon) {
        return Some(ws_canon.join(rel));
    }
    if let Ok(rel) = path.strip_prefix(ws_raw) {
        return Some(ws_canon.join(rel));
    }
    let parent_canon = canonicalize_parent_keep_leaf(path);
    if let Ok(rel) = parent_canon.strip_prefix(ws_canon) {
        return Some(ws_canon.join(rel));
    }
    if let Ok(canon) = std::fs::canonicalize(path) {
        if let Ok(rel) = canon.strip_prefix(ws_canon) {
            return Some(ws_canon.join(rel));
        }
    }
    None
}

fn load_dir_ignore_matcher(dir: &Path) -> Option<Gitignore> {
    let mut builder = GitignoreBuilder::new(dir);
    let mut added = false;
    for file_name in IGNORE_FILE_NAMES {
        let ignore_file = dir.join(file_name);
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
    if added {
        builder.build().ok()
    } else {
        None
    }
}

fn collect_ancestor_dirs_in_workspace(
    ws_raw: &Path,
    ws_canon: &Path,
    candidate: &Path,
    out: &mut HashSet<PathBuf>,
) {
    let Some(mapped) = map_into_workspace(ws_raw, ws_canon, candidate) else {
        return;
    };
    let dir = if candidate.is_file() {
        mapped.parent().unwrap_or(&mapped)
    } else {
        mapped.as_path()
    };
    if let Ok(rel) = dir.strip_prefix(ws_canon) {
        let mut cur = ws_canon.to_path_buf();
        out.insert(cur.clone());
        for comp in rel.components() {
            cur.push(comp);
            out.insert(cur.clone());
        }
    }
}

impl SensitiveWorkspaceFilter {
    fn load(workspace_root: &Path, raw_root: &Path, canon_root: &Path) -> Self {
        let ws_canon =
            std::fs::canonicalize(workspace_root).unwrap_or_else(|_| workspace_root.to_path_buf());
        let mut dir_set = HashSet::new();
        dir_set.insert(ws_canon.clone());
        collect_ancestor_dirs_in_workspace(workspace_root, &ws_canon, raw_root, &mut dir_set);
        collect_ancestor_dirs_in_workspace(workspace_root, &ws_canon, canon_root, &mut dir_set);

        let mut dirs: Vec<PathBuf> = dir_set.into_iter().collect();
        dirs.sort_by(|a, b| {
            a.components()
                .count()
                .cmp(&b.components().count())
                .then_with(|| a.cmp(b))
        });

        let mut ancestor_matchers = Vec::new();
        for dir in dirs {
            if let Some(matcher) = load_dir_ignore_matcher(&dir) {
                ancestor_matchers.push((dir, matcher));
            }
        }

        Self {
            raw_workspace_root: workspace_root.to_path_buf(),
            workspace_root: ws_canon,
            ancestor_matchers,
        }
    }

    fn is_blocked(&self, path: &Path, is_dir: bool) -> bool {
        let mapped = map_into_workspace(&self.raw_workspace_root, &self.workspace_root, path);
        let (inside_ws, check_path, rel_owned) = if let Some(in_ws) = mapped {
            let rel = in_ws
                .strip_prefix(&self.workspace_root)
                .unwrap_or(&in_ws)
                .to_string_lossy()
                .replace('\\', "/");
            (true, in_ws, rel)
        } else {
            let canon = std::fs::canonicalize(path).unwrap_or_else(|_| path.to_path_buf());
            let rel = canon.to_string_lossy().replace('\\', "/");
            (false, canon, rel)
        };
        let rel_str = rel_owned.as_str();

        if is_dir {
            if is_builtin_sensitive_dir(rel_str) {
                return true;
            }
        } else if is_builtin_sensitive_path(rel_str) {
            return true;
        }

        if !inside_ws || self.ancestor_matchers.is_empty() {
            return false;
        }

        // Evaluate deepest ancestor matcher first so nested `.pilotignore` overrides shallower rules.
        for (dir, matcher) in self.ancestor_matchers.iter().rev() {
            if check_path.strip_prefix(dir).is_err() {
                continue;
            }
            let matched = matcher.matched_path_or_any_parents(&check_path, is_dir);
            if matched.is_ignore() {
                return true;
            }
            if matched.is_whitelist() {
                return false;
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

fn configure_walker(
    base: &Path,
    respect_git_ignore: bool,
    max_filesize: Option<u64>,
) -> WalkBuilder {
    let mut walker = WalkBuilder::new(base);
    walker
        .threads(parallel_threads())
        .hidden(false)
        .follow_links(false)
        .require_git(false)
        .ignore(false)
        .git_ignore(respect_git_ignore)
        .git_global(false)
        .git_exclude(respect_git_ignore)
        .parents(respect_git_ignore)
        .max_filesize(max_filesize);
    for name in IGNORE_FILE_NAMES {
        walker.add_custom_ignore_filename(name);
    }
    walker
}

fn is_single_file_blocked(
    raw_base: &Path,
    base: &Path,
    filter: &SensitiveWorkspaceFilter,
    max_bytes: Option<u64>,
) -> bool {
    if is_builtin_sensitive_path(&raw_base.to_string_lossy())
        || filter.is_blocked(raw_base, false)
        || filter.is_blocked(base, false)
    {
        return true;
    }
    if let Some(cap) = max_bytes {
        let len = std::fs::metadata(base).map(|m| m.len()).unwrap_or(u64::MAX);
        if len > cap {
            return true;
        }
    }
    false
}

fn is_dir_root_blocked(
    raw_base: &Path,
    base: &Path,
    filter: &SensitiveWorkspaceFilter,
) -> bool {
    is_builtin_sensitive_dir(&raw_base.to_string_lossy())
        || filter.is_blocked(raw_base, true)
        || filter.is_blocked(base, true)
}

fn single_file_rel_name(base: &Path) -> String {
    base.file_name()
        .map(|n| n.to_string_lossy().to_string())
        .unwrap_or_default()
}

struct CountSink {
    count: usize,
}

impl Sink for CountSink {
    type Error = io::Error;

    fn matched(&mut self, _searcher: &Searcher, _mat: &SinkMatch<'_>) -> Result<bool, io::Error> {
        self.count += 1;
        Ok(true)
    }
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
    let base = std::fs::canonicalize(&raw_base).unwrap_or_else(|_| raw_base.clone());
    let ws = resolve_workspace_root(&base, req.workspace_root.as_deref());
    let filter = SensitiveWorkspaceFilter::load(&ws, &raw_base, &base);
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
        let rel = single_file_rel_name(&base);
        if is_single_file_blocked(&raw_base, &base, &filter, Some(MAX_FILE_BYTES))
            || !glob.matches(&rel, &rel)
        {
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

    if is_dir_root_blocked(&raw_base, &base, &filter) {
        return Ok(SearchContentResponse {
            lines: Vec::new(),
            truncated: false,
        });
    }

    let walker = configure_walker(&base, true, Some(MAX_FILE_BYTES));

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
    let base = std::fs::canonicalize(&raw_base).unwrap_or_else(|_| raw_base.clone());
    let ws = resolve_workspace_root(&base, req.workspace_root.as_deref());
    let filter = SensitiveWorkspaceFilter::load(&ws, &raw_base, &base);
    let matcher = Arc::new(
        RegexMatcherBuilder::new()
            .build(&req.pattern)
            .map_err(|e| format!("Invalid regex: {e}"))?,
    );
    let glob = GlobFilter::compile(req.glob.as_deref(), false, false)?;
    let skip = build_skip_set(&req.skipped_dirs);

    if base.is_file() {
        let rel = single_file_rel_name(&base);
        if is_single_file_blocked(&raw_base, &base, &filter, Some(MAX_FILE_BYTES))
            || !glob.matches(&rel, &rel)
        {
            return Ok(SearchFilesResponse { files: Vec::new() });
        }
        let mut searcher = SearcherBuilder::new()
            .binary_detection(BinaryDetection::quit(b'\x00'))
            .line_number(false)
            .build();
        let mut sink = CountSink { count: 0 };
        let _ = searcher.search_path(&*matcher, &base, &mut sink);
        let files = if sink.count > 0 {
            vec![FileCountEntry {
                path: rel,
                count: sink.count,
            }]
        } else {
            Vec::new()
        };
        return Ok(SearchFilesResponse { files });
    }

    if is_dir_root_blocked(&raw_base, &base, &filter) {
        return Ok(SearchFilesResponse { files: Vec::new() });
    }

    let walker = configure_walker(&base, true, Some(MAX_FILE_BYTES));
    let collected = Arc::new(Mutex::new(Vec::<FileCountEntry>::new()));
    let base_arc = Arc::new(base);
    let skip_arc = Arc::new(skip);
    let filter_arc = Arc::new(filter);
    let glob_ref = &glob;

    walker.build_parallel().run(|| {
        let mut flusher = BatchFlusher::new(Arc::clone(&collected));
        let base_arc = Arc::clone(&base_arc);
        let skip_arc = Arc::clone(&skip_arc);
        let filter_arc = Arc::clone(&filter_arc);
        let matcher = Arc::clone(&matcher);
        let mut searcher = SearcherBuilder::new()
            .binary_detection(BinaryDetection::quit(b'\x00'))
            .line_number(false)
            .build();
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
            let rel = to_rel_slash(&base_arc, &path);
            let fname = path.file_name().and_then(|n| n.to_str()).unwrap_or("");
            if !glob_ref.matches(&rel, fname) {
                return WalkState::Continue;
            }
            let mut sink = CountSink { count: 0 };
            let _ = searcher.search_path(&*matcher, &path, &mut sink);
            if sink.count > 0 {
                flusher.push(FileCountEntry {
                    path: rel,
                    count: sink.count,
                });
            }
            WalkState::Continue
        })
    });

    let mut entries = Arc::try_unwrap(collected)
        .map(|m| m.into_inner().unwrap_or_default())
        .unwrap_or_default();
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

fn scan_ide_file(
    file: &Path,
    rel: &str,
    matcher: &grep_regex::RegexMatcher,
    whole_word: bool,
    radius: usize,
    per_file_cap: usize,
) -> (Vec<IdeMatch>, bool) {
    let fname = file.file_name().and_then(|n| n.to_str()).unwrap_or("");
    if fname.ends_with(".min.js") || fname.ends_with(".min.css") {
        return (Vec::new(), false);
    }
    let Ok(bytes) = std::fs::read(file) else {
        return (Vec::new(), false);
    };
    if bytes.len() > MAX_IDE_FILE_BYTES || bytes.iter().take(BINARY_PROBE_BYTES).any(|&b| b == 0) {
        return (Vec::new(), false);
    }
    let content = String::from_utf8_lossy(&bytes);
    let lines: Vec<&str> = content.lines().collect();
    let mut matches = Vec::new();
    let mut file_truncated = false;

    for (idx, line) in lines.iter().enumerate() {
        if line.is_empty() {
            continue;
        }
        let mut cursor = 0usize;
        while cursor <= line.len() {
            let Ok(Some(m)) = grep_matcher::Matcher::find_at(matcher, line.as_bytes(), cursor) else {
                break;
            };
            let byte_start = m.start();
            let byte_end = m.end();
            if line.is_char_boundary(byte_start)
                && line.is_char_boundary(byte_end)
                && (!whole_word || has_word_boundaries(line, byte_start, byte_end))
            {
                if matches.len() >= per_file_cap {
                    file_truncated = true;
                    break;
                }
                let col_chars = line[..byte_start].chars().count() + 1;
                let len_chars = line[byte_start..byte_end].chars().count().max(1);
                let before_from = idx.saturating_sub(radius);
                let after_to = (idx + 1 + radius).min(lines.len());
                matches.push(IdeMatch {
                    path: rel.to_string(),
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
            }
            let next = byte_end.max(byte_start.saturating_add(1));
            if next <= cursor {
                break;
            }
            cursor = next;
            while cursor < line.len() && !line.is_char_boundary(cursor) {
                cursor += 1;
            }
        }
        if file_truncated {
            break;
        }
    }

    (matches, file_truncated)
}

pub fn search_ide(req: &IdeSearchRequest) -> Result<IdeSearchResponse, String> {
    let raw_base = PathBuf::from(&req.root);
    if !raw_base.exists() {
        return Err(format!("Path does not exist: {}", req.root));
    }
    if req.query.is_empty() {
        return Ok(IdeSearchResponse {
            total_matches: 0,
            file_count: 0,
            truncated: false,
            items: Vec::new(),
        });
    }
    let base = std::fs::canonicalize(&raw_base).unwrap_or_else(|_| raw_base.clone());
    let ws = resolve_workspace_root(&base, req.workspace_root.as_deref());
    let filter = SensitiveWorkspaceFilter::load(&ws, &raw_base, &base);
    let pattern = if req.regex {
        req.query.clone()
    } else {
        regex_escape(&req.query)
    };
    let matcher = Arc::new(
        RegexMatcherBuilder::new()
            .case_insensitive(!req.case_sensitive)
            .build(&pattern)
            .map_err(|e| format!("Invalid regex: {e}"))?,
    );
    let glob = GlobFilter::compile(req.file_glob.as_deref(), true, true)?;
    let skip = build_skip_set(&req.skipped_dirs);
    let limit = req.limit.clamp(1, 300);
    let radius = req.preview_radius.min(5);
    let whole_word = req.whole_word;
    let per_file_cap = IDE_PER_FILE_LIMIT.min(limit);

    if base.is_file() {
        let rel = single_file_rel_name(&base);
        if is_single_file_blocked(&raw_base, &base, &filter, Some(MAX_IDE_FILE_BYTES as u64))
            || !glob.matches(&rel, &rel)
        {
            return Ok(IdeSearchResponse {
                total_matches: 0,
                file_count: 0,
                truncated: false,
                items: Vec::new(),
            });
        }
        let (items, truncated) = scan_ide_file(&base, &rel, &matcher, whole_word, radius, per_file_cap);
        let file_count = usize::from(!items.is_empty());
        return Ok(IdeSearchResponse {
            total_matches: items.len(),
            file_count,
            truncated,
            items,
        });
    }

    if is_dir_root_blocked(&raw_base, &base, &filter) {
        return Ok(IdeSearchResponse {
            total_matches: 0,
            file_count: 0,
            truncated: false,
            items: Vec::new(),
        });
    }

    let walker = configure_walker(&base, req.respect_git_ignore, Some(MAX_IDE_FILE_BYTES as u64));
    let buckets = Arc::new(Mutex::new(Vec::<(String, Vec<IdeMatch>, bool)>::new()));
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
            let (matches, file_truncated) =
                scan_ide_file(&path, &rel, &matcher, whole_word, radius, per_file_cap);
            if !matches.is_empty() {
                found_total.fetch_add(matches.len(), Ordering::Relaxed);
                flusher.push((rel, matches, file_truncated));
            } else if file_truncated {
                any_truncated.store(true, Ordering::Relaxed);
            }
            WalkState::Continue
        })
    });

    let mut per_file = Arc::try_unwrap(buckets)
        .map(|m| m.into_inner().unwrap_or_default())
        .unwrap_or_default();
    per_file.sort_by(|a, b| a.0.cmp(&b.0));

    let mut items = Vec::new();
    let mut matched_files = 0usize;
    let mut truncated = any_truncated.load(Ordering::Relaxed);
    for (_, mut file_matches, file_truncated) in per_file {
        if items.len() >= limit {
            truncated = true;
            break;
        }
        let remaining = limit - items.len();
        if file_matches.len() > remaining {
            truncated = true;
            file_matches.truncate(remaining);
        }
        if file_truncated {
            truncated = true;
        }
        if !file_matches.is_empty() {
            matched_files += 1;
            items.extend(file_matches);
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
    let base = std::fs::canonicalize(&raw_base).unwrap_or_else(|_| raw_base.clone());
    let ws = resolve_workspace_root(&base, req.workspace_root.as_deref());
    let filter = SensitiveWorkspaceFilter::load(&ws, &raw_base, &base);
    let glob = GlobFilter::compile(Some(&req.pattern), false, false)?;
    let skip = build_skip_set(&req.skipped_dirs);
    let limit = req.limit.clamp(1, 1000);

    if is_dir_root_blocked(&raw_base, &base, &filter) {
        return Ok(GlobFilesResponse {
            files: Vec::new(),
            truncated: false,
        });
    }

    // glob_files lists filenames & mtimes without reading content, so do NOT drop >1 MiB files.
    let walker = configure_walker(&base, true, None);
    let collected = Arc::new(Mutex::new(Vec::<GlobFileEntry>::new()));
    let base_arc = Arc::new(base);
    let skip_arc = Arc::new(skip);
    let filter_arc = Arc::new(filter);
    let glob_ref = &glob;

    walker.build_parallel().run(|| {
        let mut flusher = BatchFlusher::new(Arc::clone(&collected));
        let base_arc = Arc::clone(&base_arc);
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
            let path = entry.path();
            if filter_arc.is_blocked(path, false) {
                return WalkState::Continue;
            }
            let rel = to_rel_slash(&base_arc, path);
            let fname = path.file_name().and_then(|n| n.to_str()).unwrap_or("");
            if !glob_ref.matches(&rel, fname) {
                return WalkState::Continue;
            }
            let modified_millis = entry
                .metadata()
                .ok()
                .and_then(|m| m.modified().ok())
                .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                .map(|d| d.as_millis() as i64)
                .unwrap_or(0);
            flusher.push(GlobFileEntry {
                path: rel,
                modified_millis,
            });
            WalkState::Continue
        })
    });

    let mut entries = Arc::try_unwrap(collected)
        .map(|m| m.into_inner().unwrap_or_default())
        .unwrap_or_default();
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

    #[test]
    fn enforces_nested_pilotignore_tolerates_non_utf8_and_glob_lists_large_files() {
        let dir = std::env::temp_dir().join(format!("pilot-search-edge-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(dir.join("sub/blocked")).unwrap();
        fs::create_dir_all(dir.join("sub/open")).unwrap();
        // Nested .pilotignore tries to ignore blocked/ AND unsuccessfully whitelist .env
        fs::write(dir.join("sub/.pilotignore"), "blocked/\n!.env\n").unwrap();
        fs::write(dir.join("sub/blocked/secret.txt"), "ALPHA_MATCH\n").unwrap();
        fs::write(dir.join("sub/.env"), "ALPHA_MATCH=1\n").unwrap();
        // Non-UTF-8 Latin-1/GBK text file (no NUL bytes) must be searchable in search_files & search_ide
        let mut non_utf8 = vec![0xB0, 0xA1, b' '];
        non_utf8.extend_from_slice(b"ALPHA_MATCH\nfoo ALPHA_MATCH\n");
        fs::write(dir.join("sub/open/legacy.txt"), &non_utf8).unwrap();
        // Binary file with NUL bytes must be skipped
        fs::write(dir.join("sub/open/bin.dat"), b"\x00\x01ALPHA_MATCH\n").unwrap();
        // Large > 1 MiB file: skipped by content search, but MUST be listed by glob_files
        let large_bytes = vec![b'x'; (MAX_FILE_BYTES as usize) + 4096];
        fs::write(dir.join("sub/open/big.bin"), &large_bytes).unwrap();
        // Multiple files to exercise parallel search determinism
        for i in 0..8 {
            fs::write(
                dir.join(format!("sub/open/file_{i}.txt")),
                format!("ALPHA_MATCH line {i}\nother ALPHA_MATCH\n"),
            )
            .unwrap();
        }

        let files_res = search_files(&SearchFilesRequest {
            root: dir.to_string_lossy().to_string(),
            workspace_root: Some(dir.to_string_lossy().to_string()),
            pattern: "ALPHA_MATCH".to_string(),
            glob: None,
            skipped_dirs: vec![],
        })
        .unwrap();
        let file_paths: Vec<&str> = files_res.files.iter().map(|e| e.path.as_str()).collect();
        assert!(file_paths.contains(&"sub/open/legacy.txt"), "{file_paths:?}");
        assert!(!file_paths.contains(&"sub/blocked/secret.txt"), "{file_paths:?}");
        assert!(!file_paths.contains(&"sub/.env"), "{file_paths:?}");
        assert!(!file_paths.contains(&"sub/open/bin.dat"), "{file_paths:?}");
        assert!(!file_paths.contains(&"sub/open/big.bin"), "{file_paths:?}");
        // Single-file search on >1 MiB file must also be bounded
        let big_single = search_content(&SearchContentRequest {
            root: dir.join("sub/open/big.bin").to_string_lossy().to_string(),
            workspace_root: Some(dir.to_string_lossy().to_string()),
            pattern: "xxx".to_string(),
            glob: None,
            context_lines: 0,
            limit: 10,
            skipped_dirs: vec![],
        })
        .unwrap();
        assert!(big_single.lines.is_empty());

        // Anchored regex ^ALPHA_MATCH in search_ide must only match column 1, not mid-line "foo ALPHA_MATCH"
        let ide_res = search_ide(&IdeSearchRequest {
            root: dir.to_string_lossy().to_string(),
            workspace_root: Some(dir.to_string_lossy().to_string()),
            query: "^ALPHA_MATCH".to_string(),
            case_sensitive: true,
            whole_word: false,
            regex: true,
            file_glob: None,
            limit: 100,
            preview_radius: 1,
            skipped_dirs: vec![],
            respect_git_ignore: false,
        })
        .unwrap();
        assert!(!ide_res.truncated);
        assert_eq!(ide_res.total_matches, 8);
        assert!(ide_res.items.iter().all(|m| m.column == 1));
        // Verify deterministic sorted order by path
        let sorted_paths: Vec<&str> = ide_res.items.iter().map(|m| m.path.as_str()).collect();
        let mut expected = sorted_paths.clone();
        expected.sort();
        assert_eq!(sorted_paths, expected);

        // Single-file search_ide returns filename as path and non-UTF-8 tolerance works
        let ide_single = search_ide(&IdeSearchRequest {
            root: dir.join("sub/open/legacy.txt").to_string_lossy().to_string(),
            workspace_root: Some(dir.to_string_lossy().to_string()),
            query: "ALPHA_MATCH".to_string(),
            case_sensitive: true,
            whole_word: true,
            regex: false,
            file_glob: None,
            limit: 10,
            preview_radius: 0,
            skipped_dirs: vec![],
            respect_git_ignore: false,
        })
        .unwrap();
        assert_eq!(ide_single.total_matches, 2);
        assert_eq!(ide_single.items[0].path, "legacy.txt");

        // glob_files MUST include big.bin (>1 MiB) and still exclude nested .pilotignore & .env
        let globs = glob_files(&GlobFilesRequest {
            root: dir.to_string_lossy().to_string(),
            workspace_root: Some(dir.to_string_lossy().to_string()),
            pattern: "**/*".to_string(),
            limit: 100,
            skipped_dirs: vec![],
        })
        .unwrap();
        assert!(globs.files.iter().any(|f| f.path == "sub/open/big.bin"));
        assert!(!globs.files.iter().any(|f| f.path == "sub/blocked/secret.txt" || f.path == "sub/.env"));

        #[cfg(unix)]
        {
            use std::os::unix::fs::symlink;
            let _ = symlink(dir.join("sub/.env"), dir.join("sub/open/innocent_link.txt"));
            let link_res = search_content(&SearchContentRequest {
                root: dir.join("sub/open/innocent_link.txt").to_string_lossy().to_string(),
                workspace_root: Some(dir.to_string_lossy().to_string()),
                pattern: "ALPHA_MATCH".to_string(),
                glob: None,
                context_lines: 0,
                limit: 10,
                skipped_dirs: vec![],
            })
            .unwrap();
            assert!(link_res.lines.is_empty(), "symlink to .env must be blocked");
        }

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn enforces_single_file_glob_and_blocks_ignored_root_or_external_symlink_root() {
        let dir = std::env::temp_dir().join(format!("pilot-search-rootguard-{}", std::process::id()));
        let outside =
            std::env::temp_dir().join(format!("pilot-search-outside-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let _ = fs::remove_dir_all(&outside);
        fs::create_dir_all(dir.join("sub/blocked_dir")).unwrap();
        fs::create_dir_all(dir.join("src")).unwrap();
        fs::create_dir_all(&outside).unwrap();

        fs::write(dir.join("src/App.java"), "class App { String k = \"ROOT_NEEDLE\"; }\n").unwrap();
        fs::write(
            dir.join("sub/.pilotignore"),
            "blocked_dir/\nblocked_link.txt\nblocked_link_dir/\n",
        )
        .unwrap();
        fs::write(dir.join("sub/blocked_dir/inner.txt"), "ROOT_NEEDLE\n").unwrap();
        fs::write(outside.join("ext.txt"), "ROOT_NEEDLE\n").unwrap();

        let ws = dir.to_string_lossy().to_string();
        let app_file = dir.join("src/App.java").to_string_lossy().to_string();

        // 1. Single-file glob filtering in search_content / search_files / search_ide
        let c_miss = search_content(&SearchContentRequest {
            root: app_file.clone(),
            workspace_root: Some(ws.clone()),
            pattern: "ROOT_NEEDLE".to_string(),
            glob: Some("*.ts".to_string()),
            context_lines: 0,
            limit: 10,
            skipped_dirs: vec![],
        })
        .unwrap();
        assert!(c_miss.lines.is_empty());
        let c_hit = search_content(&SearchContentRequest {
            root: app_file.clone(),
            workspace_root: Some(ws.clone()),
            pattern: "ROOT_NEEDLE".to_string(),
            glob: Some("*.java".to_string()),
            context_lines: 0,
            limit: 10,
            skipped_dirs: vec![],
        })
        .unwrap();
        assert_eq!(c_hit.lines.len(), 1);

        let f_miss = search_files(&SearchFilesRequest {
            root: app_file.clone(),
            workspace_root: Some(ws.clone()),
            pattern: "ROOT_NEEDLE".to_string(),
            glob: Some("*.ts".to_string()),
            skipped_dirs: vec![],
        })
        .unwrap();
        assert!(f_miss.files.is_empty());
        let f_hit = search_files(&SearchFilesRequest {
            root: app_file.clone(),
            workspace_root: Some(ws.clone()),
            pattern: "ROOT_NEEDLE".to_string(),
            glob: Some("*.java".to_string()),
            skipped_dirs: vec![],
        })
        .unwrap();
        assert_eq!(f_hit.files.len(), 1);

        let ide_miss = search_ide(&IdeSearchRequest {
            root: app_file.clone(),
            workspace_root: Some(ws.clone()),
            query: "ROOT_NEEDLE".to_string(),
            case_sensitive: true,
            whole_word: false,
            regex: false,
            file_glob: Some("*.ts".to_string()),
            limit: 10,
            preview_radius: 0,
            skipped_dirs: vec![],
            respect_git_ignore: false,
        })
        .unwrap();
        assert_eq!(ide_miss.total_matches, 0);
        let ide_hit = search_ide(&IdeSearchRequest {
            root: app_file,
            workspace_root: Some(ws.clone()),
            query: "ROOT_NEEDLE".to_string(),
            case_sensitive: true,
            whole_word: false,
            regex: false,
            file_glob: Some("App".to_string()),
            limit: 10,
            preview_radius: 0,
            skipped_dirs: vec![],
            respect_git_ignore: false,
        })
        .unwrap();
        assert_eq!(ide_hit.total_matches, 1);

        // 2. Directory blocked by nested .pilotignore passed directly as `root`
        let blocked_dir = dir.join("sub/blocked_dir").to_string_lossy().to_string();
        assert!(search_content(&SearchContentRequest {
            root: blocked_dir.clone(),
            workspace_root: Some(ws.clone()),
            pattern: "ROOT_NEEDLE".to_string(),
            glob: None,
            context_lines: 0,
            limit: 10,
            skipped_dirs: vec![],
        })
        .unwrap()
        .lines
        .is_empty());
        assert!(search_files(&SearchFilesRequest {
            root: blocked_dir.clone(),
            workspace_root: Some(ws.clone()),
            pattern: "ROOT_NEEDLE".to_string(),
            glob: None,
            skipped_dirs: vec![],
        })
        .unwrap()
        .files
        .is_empty());
        assert_eq!(
            search_ide(&IdeSearchRequest {
                root: blocked_dir.clone(),
                workspace_root: Some(ws.clone()),
                query: "ROOT_NEEDLE".to_string(),
                case_sensitive: true,
                whole_word: false,
                regex: false,
                file_glob: None,
                limit: 10,
                preview_radius: 0,
                skipped_dirs: vec![],
                respect_git_ignore: false,
            })
            .unwrap()
            .total_matches,
            0
        );
        assert!(glob_files(&GlobFilesRequest {
            root: blocked_dir,
            workspace_root: Some(ws.clone()),
            pattern: "**/*".to_string(),
            limit: 10,
            skipped_dirs: vec![],
        })
        .unwrap()
        .files
        .is_empty());

        // 3. Symlink file and symlink dir inside nested subdir pointing OUTSIDE workspace while blocked by sub/.pilotignore
        #[cfg(unix)]
        {
            use std::os::unix::fs::symlink;
            let link_file = dir.join("sub/blocked_link.txt");
            let link_dir = dir.join("sub/blocked_link_dir");
            symlink(outside.join("ext.txt"), &link_file).unwrap();
            symlink(&outside, &link_dir).unwrap();

            let lf = link_file.to_string_lossy().to_string();
            assert!(search_content(&SearchContentRequest {
                root: lf.clone(),
                workspace_root: Some(ws.clone()),
                pattern: "ROOT_NEEDLE".to_string(),
                glob: None,
                context_lines: 0,
                limit: 10,
                skipped_dirs: vec![],
            })
            .unwrap()
            .lines
            .is_empty());
            assert!(search_files(&SearchFilesRequest {
                root: lf.clone(),
                workspace_root: Some(ws.clone()),
                pattern: "ROOT_NEEDLE".to_string(),
                glob: None,
                skipped_dirs: vec![],
            })
            .unwrap()
            .files
            .is_empty());
            assert_eq!(
                search_ide(&IdeSearchRequest {
                    root: lf,
                    workspace_root: Some(ws.clone()),
                    query: "ROOT_NEEDLE".to_string(),
                    case_sensitive: true,
                    whole_word: false,
                    regex: false,
                    file_glob: None,
                    limit: 10,
                    preview_radius: 0,
                    skipped_dirs: vec![],
                    respect_git_ignore: false,
                })
                .unwrap()
                .total_matches,
                0
            );

            let ld = link_dir.to_string_lossy().to_string();
            assert!(search_content(&SearchContentRequest {
                root: ld.clone(),
                workspace_root: Some(ws.clone()),
                pattern: "ROOT_NEEDLE".to_string(),
                glob: None,
                context_lines: 0,
                limit: 10,
                skipped_dirs: vec![],
            })
            .unwrap()
            .lines
            .is_empty());
            assert!(search_files(&SearchFilesRequest {
                root: ld.clone(),
                workspace_root: Some(ws.clone()),
                pattern: "ROOT_NEEDLE".to_string(),
                glob: None,
                skipped_dirs: vec![],
            })
            .unwrap()
            .files
            .is_empty());
            assert_eq!(
                search_ide(&IdeSearchRequest {
                    root: ld.clone(),
                    workspace_root: Some(ws.clone()),
                    query: "ROOT_NEEDLE".to_string(),
                    case_sensitive: true,
                    whole_word: false,
                    regex: false,
                    file_glob: None,
                    limit: 10,
                    preview_radius: 0,
                    skipped_dirs: vec![],
                    respect_git_ignore: false,
                })
                .unwrap()
                .total_matches,
                0
            );
            assert!(glob_files(&GlobFilesRequest {
                root: ld,
                workspace_root: Some(ws),
                pattern: "**/*".to_string(),
                limit: 10,
                skipped_dirs: vec![],
            })
            .unwrap()
            .files
            .is_empty());
        }

        let _ = fs::remove_dir_all(&dir);
        let _ = fs::remove_dir_all(&outside);
    }
}
