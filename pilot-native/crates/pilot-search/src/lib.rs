use globset::{Glob, GlobSet, GlobSetBuilder};
use grep_regex::RegexMatcherBuilder;
use grep_searcher::sinks::UTF8;
use grep_searcher::{BinaryDetection, Searcher, SearcherBuilder, Sink, SinkContext, SinkMatch};
use ignore::WalkBuilder;
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, HashSet};
use std::io;
use std::path::{Path, PathBuf};
use std::time::UNIX_EPOCH;

const MAX_FILE_BYTES: u64 = 1024 * 1024;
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

#[derive(Debug, Clone, Deserialize)]
pub struct SearchContentRequest {
    pub root: String,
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

fn build_skip_set(extra: &[String]) -> HashSet<String> {
    let mut set: HashSet<String> = DEFAULT_SKIPPED_DIRS.iter().map(|s| s.to_string()).collect();
    for s in extra {
        if !s.trim().is_empty() {
            set.insert(s.trim().to_string());
        }
    }
    set
}

fn build_glob(pattern: Option<&str>) -> Result<Option<GlobSet>, String> {
    let Some(raw) = pattern.map(str::trim).filter(|s| !s.is_empty()) else {
        return Ok(None);
    };
    let mut builder = GlobSetBuilder::new();
    let normalized = raw.replace('\\', "/");
    let glob = Glob::new(&normalized).map_err(|e| format!("Invalid glob: {e}"))?;
    builder.add(glob);
    if !normalized.contains('/') && !normalized.starts_with("**/") {
        if let Ok(nested) = Glob::new(&format!("**/{normalized}")) {
            builder.add(nested);
        }
    }
    builder
        .build()
        .map(Some)
        .map_err(|e| format!("Invalid glob set: {e}"))
}

fn to_rel_slash(base: &Path, path: &Path) -> String {
    path.strip_prefix(base)
        .unwrap_or(path)
        .to_string_lossy()
        .replace('\\', "/")
}

fn collect_candidate_files(
    base: &Path,
    glob: &Option<GlobSet>,
    skip_dirs: &HashSet<String>,
) -> Vec<PathBuf> {
    if base.is_file() {
        return vec![base.to_path_buf()];
    }
    let mut files = Vec::new();
    let mut walker = WalkBuilder::new(base);
    walker
        .hidden(false)
        .follow_links(false)
        .require_git(false)
        .git_ignore(true)
        .git_global(false)
        .git_exclude(true)
        .parents(true)
        .max_filesize(Some(MAX_FILE_BYTES));

    let skip_clone = skip_dirs.clone();
    walker.filter_entry(move |entry| {
        if entry.depth() == 0 {
            return true;
        }
        if entry.file_type().map(|ft| ft.is_dir()).unwrap_or(false) {
            if let Some(name) = entry.file_name().to_str() {
                if skip_clone.contains(name) {
                    return false;
                }
            }
        }
        true
    });

    for result in walker.build().flatten() {
        if !result.file_type().map(|ft| ft.is_file()).unwrap_or(false) {
            continue;
        }
        let path = result.into_path();
        if let Some(gs) = glob {
            let rel = to_rel_slash(base, &path);
            let fname = path.file_name().and_then(|n| n.to_str()).unwrap_or("");
            if !gs.is_match(&rel) && !gs.is_match(fname) {
                continue;
            }
        }
        files.push(path);
    }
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
    let base = PathBuf::from(&req.root);
    if !base.exists() {
        return Err(format!("Path does not exist: {}", req.root));
    }
    let matcher = RegexMatcherBuilder::new()
        .build(&req.pattern)
        .map_err(|e| format!("Invalid regex: {e}"))?;
    let glob = build_glob(req.glob.as_deref())?;
    let skip = build_skip_set(&req.skipped_dirs);
    let files = collect_candidate_files(&base, &glob, &skip);

    let limit = req.limit.clamp(1, 2000);
    let mut searcher = SearcherBuilder::new()
        .binary_detection(BinaryDetection::quit(b'\x00'))
        .line_number(true)
        .before_context(req.context_lines.min(5))
        .after_context(req.context_lines.min(5))
        .build();

    let mut all_lines = Vec::new();
    let mut truncated = false;

    for file in files {
        if all_lines.len() >= limit {
            truncated = true;
            break;
        }
        let rel = if base.is_file() {
            file.file_name()
                .map(|n| n.to_string_lossy().to_string())
                .unwrap_or_default()
        } else {
            to_rel_slash(&base, &file)
        };
        let remaining = limit - all_lines.len();
        let mut collector = ContentCollector {
            rel_path: rel,
            limit: remaining + 1,
            out: Vec::new(),
            pending_sep: !all_lines.is_empty() && req.context_lines > 0,
            truncated: false,
        };
        let _ = searcher.search_path(&matcher, &file, &mut collector);
        if collector.out.len() > remaining || collector.truncated {
            truncated = true;
            collector.out.truncate(remaining);
        }
        all_lines.extend(collector.out);
    }

    Ok(SearchContentResponse {
        lines: all_lines,
        truncated,
    })
}

pub fn search_files(req: &SearchFilesRequest) -> Result<SearchFilesResponse, String> {
    let base = PathBuf::from(&req.root);
    if !base.exists() {
        return Err(format!("Path does not exist: {}", req.root));
    }
    let matcher = RegexMatcherBuilder::new()
        .build(&req.pattern)
        .map_err(|e| format!("Invalid regex: {e}"))?;
    let glob = build_glob(req.glob.as_deref())?;
    let skip = build_skip_set(&req.skipped_dirs);
    let files = collect_candidate_files(&base, &glob, &skip);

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

pub fn search_ide(req: &IdeSearchRequest) -> Result<IdeSearchResponse, String> {
    let base = PathBuf::from(&req.root);
    if !base.exists() {
        return Err(format!("Path does not exist: {}", req.root));
    }
    let mut pattern = if req.regex {
        req.query.clone()
    } else {
        regex_escape(&req.query)
    };
    if req.whole_word {
        pattern = format!(r"\b(?:{pattern})\b");
    }
    let matcher = RegexMatcherBuilder::new()
        .case_insensitive(!req.case_sensitive)
        .build(&pattern)
        .map_err(|e| format!("Invalid regex: {e}"))?;
    let glob = build_glob(req.file_glob.as_deref())?;
    let skip = build_skip_set(&req.skipped_dirs);
    let files = collect_candidate_files(&base, &glob, &skip);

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
                if items.len() >= limit || per_file >= 40 {
                    truncated = true;
                    break;
                }
                let byte_start = cursor + m.start();
                let byte_end = cursor + m.end();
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
    let base = PathBuf::from(&req.root);
    if !base.is_dir() {
        return Err(format!("Not a directory: {}", req.root));
    }
    let glob = build_glob(Some(&req.pattern))?;
    let skip = build_skip_set(&req.skipped_dirs);
    let files = collect_candidate_files(&base, &glob, &skip);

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
    fn searches_and_globs_respecting_skips() {
        let dir = std::env::temp_dir().join(format!("pilot-search-test-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(dir.join("src")).unwrap();
        fs::create_dir_all(dir.join("gen")).unwrap();
        fs::create_dir_all(dir.join("node_modules/pkg")).unwrap();
        fs::write(dir.join(".gitignore"), "gen/\n").unwrap();
        fs::write(dir.join("src/App.java"), "class App {\n  void helloWorld() {}\n}\n").unwrap();
        fs::write(dir.join("gen/Generated.java"), "class Generated { void helloWorld() {} }\n").unwrap();
        fs::write(dir.join("node_modules/pkg/dep.js"), "helloWorld();\n").unwrap();

        let counts = search_files(&SearchFilesRequest {
            root: dir.to_string_lossy().to_string(),
            pattern: "helloWorld".to_string(),
            glob: Some("*.java".to_string()),
            skipped_dirs: vec![],
        })
        .unwrap();
        assert_eq!(counts.files.len(), 1);
        assert_eq!(counts.files[0].path, "src/App.java");
        assert_eq!(counts.files[0].count, 1);

        let content = search_content(&SearchContentRequest {
            root: dir.to_string_lossy().to_string(),
            pattern: "helloWorld".to_string(),
            glob: None,
            context_lines: 1,
            limit: 50,
            skipped_dirs: vec![],
        })
        .unwrap();
        assert!(content.lines.iter().any(|l| l.path == "src/App.java" && !l.is_context));
        assert!(!content.lines.iter().any(|l| l.path.contains("node_modules")));

        let globs = glob_files(&GlobFilesRequest {
            root: dir.to_string_lossy().to_string(),
            pattern: "**/*.java".to_string(),
            limit: 50,
            skipped_dirs: vec![],
        })
        .unwrap();
        assert_eq!(globs.files.len(), 1);
        assert_eq!(globs.files[0].path, "src/App.java");

        let ide = search_ide(&IdeSearchRequest {
            root: dir.to_string_lossy().to_string(),
            query: "helloWorld".to_string(),
            case_sensitive: true,
            whole_word: true,
            regex: false,
            file_glob: Some("*.java".to_string()),
            limit: 20,
            preview_radius: 1,
            skipped_dirs: vec![],
        })
        .unwrap();
        assert_eq!(ide.total_matches, 1);
        assert_eq!(ide.items[0].line, 2);
        assert_eq!(ide.items[0].column, 8);

        let _ = fs::remove_dir_all(&dir);
    }
}
