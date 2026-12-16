use crate::is_cjk;
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet, VecDeque};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, OnceLock};
use tantivy::collector::TopDocs;
use tantivy::directory::MmapDirectory;
use tantivy::query::{AllQuery, BooleanQuery, BoostQuery, Occur, Query, TermQuery};
use tantivy::schema::{
    Field, IndexRecordOption, Schema, TextFieldIndexing, TextOptions, Value, STORED, STRING,
};
use tantivy::tokenizer::{
    Language, Stemmer, TextAnalyzer, Token, TokenStream, Tokenizer,
};
use tantivy::{Index, IndexReader, ReloadPolicy, TantivyDocument, Term};

pub const MAX_CACHED_INDEXES: usize = 16;
pub const MAX_DOC_BYTES: usize = 256 * 1024;
pub const MAX_SEARCH_LIMIT: usize = 100;
const MAX_UPSERT_BATCH: usize = 1_000;
const MAX_QUERY_BYTES: usize = 8 * 1024;
const MAX_QUERY_TERMS: usize = 64;
const INDEX_WRITER_HEAP_BYTES: usize = 15_000_000;
const TOKENIZER_NAME: &str = "pilot_multilingual";
const SEMANTIC_DIM: usize = 512;
const SEMANTIC_FALLBACK_SCAN_CAP: usize = 512;
const MIN_PURE_SEMANTIC_SCORE: f64 = 0.12;

#[derive(Deserialize)]
pub struct IndexDocument {
    pub id: String,
    #[serde(default)]
    pub title: String,
    pub body: String,
    #[serde(default)]
    pub tags: String,
    #[serde(default)]
    pub updated_at: String,
}

#[derive(Deserialize)]
pub struct IndexUpsertRequest {
    pub index_dir: String,
    #[serde(default)]
    pub namespace: Option<String>,
    pub documents: Vec<IndexDocument>,
}

#[derive(Serialize)]
pub struct IndexUpsertResponse {
    pub indexed: usize,
    pub index_path: String,
}

#[derive(Deserialize)]
pub struct IndexDeleteRequest {
    pub index_dir: String,
    #[serde(default)]
    pub namespace: Option<String>,
    #[serde(default)]
    pub ids: Vec<String>,
    #[serde(default)]
    pub clear_all: bool,
}

#[derive(Serialize)]
pub struct IndexDeleteResponse {
    pub deleted: usize,
}

#[derive(Deserialize)]
pub struct HybridSearchRequest {
    pub index_dir: String,
    #[serde(default)]
    pub namespace: Option<String>,
    pub query: String,
    #[serde(default)]
    pub limit: Option<usize>,
    #[serde(default)]
    pub bm25_weight: Option<f64>,
    #[serde(default)]
    pub semantic_weight: Option<f64>,
    #[serde(default)]
    pub filter_tag: Option<String>,
}

#[derive(Serialize)]
pub struct HybridSearchHit {
    pub id: String,
    pub score: f64,
    pub bm25_score: f64,
    pub semantic_score: f64,
    pub title: String,
    pub tags: String,
}

#[derive(Serialize)]
pub struct HybridSearchResponse {
    pub hits: Vec<HybridSearchHit>,
}

/// Custom multilingual tokenizer: Unicode Latin/digit words + camelCase/acronym splits +
/// English stemming + CJK unigrams and overlapping bigrams.
#[derive(Clone, Default)]
pub struct PilotMultilingualTokenizer;

pub struct PilotTokenStream {
    tokens: Vec<Token>,
    cursor: usize,
    current: Token,
}

impl Tokenizer for PilotMultilingualTokenizer {
    type TokenStream<'a> = PilotTokenStream;

    fn token_stream<'a>(&'a mut self, text: &'a str) -> Self::TokenStream<'a> {
        let raw_terms = extract_multilingual_terms(text);
        let mut tokens = Vec::with_capacity(raw_terms.len());
        for (pos, (term, offset_from, offset_to)) in raw_terms.into_iter().enumerate() {
            tokens.push(Token {
                offset_from,
                offset_to,
                position: pos,
                text: term,
                position_length: 1,
            });
        }
        PilotTokenStream {
            tokens,
            cursor: 0,
            current: Token::default(),
        }
    }
}

impl TokenStream for PilotTokenStream {
    fn advance(&mut self) -> bool {
        if self.cursor >= self.tokens.len() {
            return false;
        }
        self.current = self.tokens[self.cursor].clone();
        self.cursor += 1;
        true
    }

    fn token(&self) -> &Token {
        &self.current
    }

    fn token_mut(&mut self) -> &mut Token {
        &mut self.current
    }
}

fn stem_english_word(word: &str) -> Option<String> {
    if word.len() < 4 || !word.bytes().all(|b| b.is_ascii_alphabetic()) {
        return None;
    }
    let mut analyzer = TextAnalyzer::builder(tantivy::tokenizer::RawTokenizer::default())
        .filter(Stemmer::new(Language::English))
        .build();
    let mut stream = analyzer.token_stream(word);
    if stream.advance() {
        let stemmed = stream.token().text.as_str();
        if !stemmed.is_empty() && stemmed != word {
            return Some(stemmed.to_string());
        }
    }
    None
}

pub fn extract_multilingual_terms(text: &str) -> Vec<(String, usize, usize)> {
    let mut out: Vec<(String, usize, usize)> = Vec::new();
    let mut word_buf = String::new();
    let mut word_start = 0usize;
    let mut word_end = 0usize;
    let mut cjk_run: Vec<(char, usize, usize)> = Vec::new();

    let flush_word = |buf: &mut String, start: usize, end: usize, dest: &mut Vec<(String, usize, usize)>| {
        if buf.is_empty() {
            return;
        }
        let lower = buf.to_lowercase();
        let mut emitted: HashSet<String> = HashSet::new();
        if lower.chars().count() >= 2 && emitted.insert(lower.clone()) {
            dest.push((lower.clone(), start, end));
        }
        if let Some(stem) = stem_english_word(&lower) {
            if stem.len() >= 2 && emitted.insert(stem.clone()) {
                dest.push((stem, start, end));
            }
        }
        // CamelCase + acronym splitting for ASCII identifiers
        if buf.is_ascii() {
            let bytes = buf.as_bytes();
            let mut sub_start = 0usize;
            for i in 1..bytes.len() {
                let prev = bytes[i - 1];
                let curr = bytes[i];
                let next = bytes.get(i + 1).copied();
                let boundary = (curr.is_ascii_uppercase() && !prev.is_ascii_uppercase())
                    || (curr.is_ascii_uppercase()
                        && prev.is_ascii_uppercase()
                        && next.is_some_and(|n| n.is_ascii_lowercase()))
                    || (curr.is_ascii_digit() != prev.is_ascii_digit());
                if boundary {
                    if i - sub_start >= 2 {
                        let sub = buf[sub_start..i].to_ascii_lowercase();
                        if emitted.insert(sub.clone()) {
                            dest.push((sub.clone(), start + sub_start, start + i));
                        }
                        if let Some(stem) = stem_english_word(&sub) {
                            if stem.len() >= 2 && emitted.insert(stem.clone()) {
                                dest.push((stem, start + sub_start, start + i));
                            }
                        }
                    }
                    sub_start = i;
                }
            }
            if sub_start > 0 && bytes.len() - sub_start >= 2 {
                let sub = buf[sub_start..].to_ascii_lowercase();
                if emitted.insert(sub.clone()) {
                    dest.push((sub.clone(), start + sub_start, end));
                }
                if let Some(stem) = stem_english_word(&sub) {
                    if stem.len() >= 2 && emitted.insert(stem.clone()) {
                        dest.push((stem, start + sub_start, end));
                    }
                }
            }
        }
        buf.clear();
    };

    let flush_cjk = |run: &mut Vec<(char, usize, usize)>, dest: &mut Vec<(String, usize, usize)>| {
        if run.is_empty() {
            return;
        }
        for &(ch, s, e) in run.iter() {
            dest.push((ch.to_string(), s, e));
        }
        for pair in run.windows(2) {
            let mut bi = String::with_capacity(8);
            bi.push(pair[0].0);
            bi.push(pair[1].0);
            dest.push((bi, pair[0].1, pair[1].2));
        }
        run.clear();
    };

    for (idx, ch) in text.char_indices() {
        let ch_end = idx + ch.len_utf8();
        if is_cjk(ch) {
            flush_word(&mut word_buf, word_start, word_end, &mut out);
            cjk_run.push((ch, idx, ch_end));
        } else if ch.is_alphanumeric() {
            flush_cjk(&mut cjk_run, &mut out);
            if word_buf.is_empty() {
                word_start = idx;
            }
            word_buf.push(ch);
            word_end = ch_end;
        } else {
            flush_word(&mut word_buf, word_start, word_end, &mut out);
            flush_cjk(&mut cjk_run, &mut out);
        }
    }
    flush_word(&mut word_buf, word_start, word_end, &mut out);
    flush_cjk(&mut cjk_run, &mut out);
    out
}

#[derive(Clone, Copy)]
struct IndexFields {
    id: Field,
    title: Field,
    body: Field,
    tags: Field,
    updated_at: Field,
}

struct CachedIndex {
    index: Index,
    reader: IndexReader,
    fields: IndexFields,
}

struct IndexLruCache {
    order: VecDeque<PathBuf>,
    entries: HashMap<PathBuf, CachedIndex>,
}

impl IndexLruCache {
    fn new() -> Self {
        Self {
            order: VecDeque::new(),
            entries: HashMap::new(),
        }
    }

    fn touch(&mut self, key: &Path) {
        if let Some(pos) = self.order.iter().position(|k| k == key) {
            let existing = self.order.remove(pos).unwrap();
            self.order.push_back(existing);
        }
    }

    fn insert(&mut self, key: PathBuf, entry: CachedIndex) {
        if self.entries.contains_key(&key) {
            self.entries.insert(key.clone(), entry);
            self.touch(&key);
            return;
        }
        while self.entries.len() >= MAX_CACHED_INDEXES {
            if let Some(oldest) = self.order.pop_front() {
                self.entries.remove(&oldest);
            } else {
                break;
            }
        }
        self.order.push_back(key.clone());
        self.entries.insert(key, entry);
    }

    fn get_or_open(&mut self, path: &Path) -> Result<&mut CachedIndex, String> {
        let key = path.to_path_buf();
        if self.entries.contains_key(&key) {
            self.touch(&key);
            return Ok(self.entries.get_mut(&key).unwrap());
        }
        let opened = open_or_create_index(path)?;
        self.insert(key.clone(), opened);
        Ok(self.entries.get_mut(&key).unwrap())
    }

    #[cfg(test)]
    fn len(&self) -> usize {
        self.entries.len()
    }
}

static INDEX_CACHE: OnceLock<Mutex<IndexLruCache>> = OnceLock::new();

fn cache() -> &'static Mutex<IndexLruCache> {
    INDEX_CACHE.get_or_init(|| Mutex::new(IndexLruCache::new()))
}

fn build_schema() -> (Schema, IndexFields) {
    let mut builder = Schema::builder();
    let text_indexing = TextFieldIndexing::default()
        .set_tokenizer(TOKENIZER_NAME)
        .set_index_option(IndexRecordOption::WithFreqsAndPositions);
    let text_opts = TextOptions::default()
        .set_indexing_options(text_indexing)
        .set_stored();

    let id = builder.add_text_field("id", STRING | STORED);
    let title = builder.add_text_field("title", text_opts.clone());
    let body = builder.add_text_field("body", text_opts.clone());
    let tags = builder.add_text_field("tags", text_opts);
    let updated_at = builder.add_text_field("updated_at", STRING | STORED);
    (
        builder.build(),
        IndexFields {
            id,
            title,
            body,
            tags,
            updated_at,
        },
    )
}

fn resolve_index_path(index_dir: &str, namespace: Option<&str>) -> Result<PathBuf, String> {
    let dir = index_dir.trim();
    if dir.is_empty() || dir.contains('\0') {
        return Err("Invalid index_dir".to_string());
    }
    let ns = namespace.unwrap_or("default").trim();
    let ns = if ns.is_empty() { "default" } else { ns };
    if ns.len() > 64
        || ns == "."
        || ns == ".."
        || !ns
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.'))
    {
        return Err(format!("Invalid index namespace: {ns}"));
    }
    Ok(PathBuf::from(dir).join(ns))
}

fn open_or_create_index(path: &Path) -> Result<CachedIndex, String> {
    fs::create_dir_all(path)
        .map_err(|e| format!("Failed to create index directory {}: {e}", path.display()))?;
    let (schema, fields) = build_schema();
    let dir = MmapDirectory::open(path)
        .map_err(|e| format!("Failed to open MmapDirectory {}: {e}", path.display()))?;
    let index = Index::open_or_create(dir, schema)
        .map_err(|e| format!("Failed to open or create Tantivy index: {e}"))?;
    index
        .tokenizers()
        .register(TOKENIZER_NAME, TextAnalyzer::from(PilotMultilingualTokenizer));
    let reader = index
        .reader_builder()
        .reload_policy(ReloadPolicy::Manual)
        .try_into()
        .map_err(|e| format!("Failed to build Tantivy reader: {e}"))?;
    Ok(CachedIndex {
        index,
        reader,
        fields,
    })
}

pub fn index_upsert(req: &IndexUpsertRequest) -> Result<IndexUpsertResponse, String> {
    if req.documents.len() > MAX_UPSERT_BATCH {
        return Err(format!(
            "Upsert batch exceeds safety limit ({MAX_UPSERT_BATCH} documents)"
        ));
    }
    for doc in &req.documents {
        if doc.id.trim().is_empty() || doc.id.len() > 256 {
            return Err("Document id must be 1..=256 bytes".to_string());
        }
        let doc_bytes = doc
            .title
            .len()
            .saturating_add(doc.body.len())
            .saturating_add(doc.tags.len());
        if doc_bytes > MAX_DOC_BYTES {
            return Err(format!(
                "Document '{}' exceeds 256 KiB safety limit ({doc_bytes} bytes)",
                doc.id
            ));
        }
    }

    let path = resolve_index_path(&req.index_dir, req.namespace.as_deref())?;
    let mut guard = cache()
        .lock()
        .map_err(|_| "NLP index cache lock poisoned".to_string())?;
    let entry = guard.get_or_open(&path)?;
    let fields = entry.fields;

    let mut writer = entry
        .index
        .writer::<TantivyDocument>(INDEX_WRITER_HEAP_BYTES)
        .map_err(|e| format!("Failed to open Tantivy writer: {e}"))?;

    let mut indexed = 0usize;
    for doc in &req.documents {
        let id_clean = doc.id.trim();
        writer.delete_term(Term::from_field_text(fields.id, id_clean));
        let mut tdoc = TantivyDocument::default();
        tdoc.add_text(fields.id, id_clean);
        tdoc.add_text(fields.title, &doc.title);
        tdoc.add_text(fields.body, &doc.body);
        tdoc.add_text(fields.tags, &doc.tags);
        tdoc.add_text(fields.updated_at, &doc.updated_at);
        writer
            .add_document(tdoc)
            .map_err(|e| format!("Failed to add Tantivy document: {e}"))?;
        indexed += 1;
    }
    writer
        .commit()
        .map_err(|e| format!("Failed to commit Tantivy index: {e}"))?;
    drop(writer);
    entry
        .reader
        .reload()
        .map_err(|e| format!("Failed to reload Tantivy reader: {e}"))?;

    Ok(IndexUpsertResponse {
        indexed,
        index_path: path.to_string_lossy().to_string(),
    })
}

pub fn index_delete(req: &IndexDeleteRequest) -> Result<IndexDeleteResponse, String> {
    if req.ids.len() > MAX_UPSERT_BATCH {
        return Err(format!(
            "Delete batch exceeds safety limit ({MAX_UPSERT_BATCH} ids)"
        ));
    }
    let path = resolve_index_path(&req.index_dir, req.namespace.as_deref())?;
    if !path.join("meta.json").exists() {
        return Ok(IndexDeleteResponse { deleted: 0 });
    }
    let mut guard = cache()
        .lock()
        .map_err(|_| "NLP index cache lock poisoned".to_string())?;
    let entry = guard.get_or_open(&path)?;
    let fields = entry.fields;
    let mut writer = entry
        .index
        .writer::<TantivyDocument>(INDEX_WRITER_HEAP_BYTES)
        .map_err(|e| format!("Failed to open Tantivy writer: {e}"))?;

    let mut deleted = 0usize;
    if req.clear_all {
        writer
            .delete_all_documents()
            .map_err(|e| format!("Failed to clear Tantivy index: {e}"))?;
        deleted = 1;
    } else {
        for id in &req.ids {
            let trimmed = id.trim();
            if !trimmed.is_empty() {
                writer.delete_term(Term::from_field_text(fields.id, trimmed));
                deleted += 1;
            }
        }
    }
    writer
        .commit()
        .map_err(|e| format!("Failed to commit Tantivy delete: {e}"))?;
    drop(writer);
    entry
        .reader
        .reload()
        .map_err(|e| format!("Failed to reload Tantivy reader: {e}"))?;
    Ok(IndexDeleteResponse { deleted })
}

fn fnv1a_64(bytes: &[u8]) -> u64 {
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for &b in bytes {
        hash ^= u64::from(b);
        hash = hash.wrapping_mul(0x0100_0000_01b3);
    }
    hash
}

fn add_feature(vec: &mut [f32; SEMANTIC_DIM], key: &str, weight: f32) {
    let h = fnv1a_64(key.as_bytes());
    let idx = (h as usize) % SEMANTIC_DIM;
    let sign = if ((h >> 32) & 1) == 0 { 1.0f32 } else { -1.0f32 };
    vec[idx] += sign * weight;
}

/// Deterministic lightweight local embedding: signed feature hashing over
/// multilingual tokens + character 3-grams + CJK skip-bigrams (e.g. 单测 <-> 单元测试).
fn build_semantic_vector(title: &str, body: &str, tags: &str) -> [f32; SEMANTIC_DIM] {
    let mut vec = [0.0f32; SEMANTIC_DIM];

    let mut ingest = |text: &str, field_weight: f32| {
        for (term, _, _) in extract_multilingual_terms(text) {
            add_feature(&mut vec, &format!("t:{term}"), 1.0 * field_weight);
        }
        let chars: Vec<char> = text
            .chars()
            .filter(|c| c.is_alphanumeric() || is_cjk(*c))
            .map(|c| c.to_ascii_lowercase())
            .take(4096)
            .collect();
        // Character 3-grams for morphological similarity & typo tolerance
        for win in chars.windows(3) {
            let mut g = String::with_capacity(12);
            g.push('3');
            g.push(':');
            g.push(win[0]);
            g.push(win[1]);
            g.push(win[2]);
            add_feature(&mut vec, &g, 0.55 * field_weight);
        }
        // CJK skip-bigrams (distance 1..=3) to match Chinese abbreviations (e.g. 单测 -> 单元测试)
        let cjk_chars: Vec<char> = chars.iter().copied().filter(|&c| is_cjk(c)).take(512).collect();
        for i in 0..cjk_chars.len() {
            for gap in 1..=3 {
                if i + gap < cjk_chars.len() {
                    let mut sg = String::with_capacity(10);
                    sg.push('s');
                    sg.push(':');
                    sg.push(cjk_chars[i]);
                    sg.push(cjk_chars[i + gap]);
                    let w = if gap == 1 { 0.8 } else { 0.45 };
                    add_feature(&mut vec, &sg, w * field_weight);
                }
            }
        }
    };

    if !title.is_empty() {
        ingest(title, 2.0);
    }
    if !tags.is_empty() {
        ingest(tags, 1.2);
    }
    if !body.is_empty() {
        ingest(body, 1.0);
    }

    let norm = vec.iter().map(|&x| x * x).sum::<f32>().sqrt();
    if norm > 1e-6 {
        for x in &mut vec {
            *x /= norm;
        }
    }
    vec
}

fn cosine_similarity(a: &[f32; SEMANTIC_DIM], b: &[f32; SEMANTIC_DIM]) -> f64 {
    let dot: f32 = a.iter().zip(b.iter()).map(|(x, y)| x * y).sum();
    f64::from(dot).clamp(0.0, 1.0)
}

fn first_str_field(doc: &TantivyDocument, field: Field) -> String {
    doc.get_first(field)
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string()
}

pub fn hybrid_search(req: &HybridSearchRequest) -> Result<HybridSearchResponse, String> {
    let query_text = req.query.trim();
    if query_text.is_empty() {
        return Ok(HybridSearchResponse { hits: Vec::new() });
    }
    if query_text.len() > MAX_QUERY_BYTES {
        return Err(format!(
            "Search query exceeds safety limit ({MAX_QUERY_BYTES} bytes)"
        ));
    }
    let path = resolve_index_path(&req.index_dir, req.namespace.as_deref())?;
    if !path.join("meta.json").exists() {
        return Ok(HybridSearchResponse { hits: Vec::new() });
    }

    let limit = req.limit.unwrap_or(20).clamp(1, MAX_SEARCH_LIMIT);
    let raw_bm25_w = req.bm25_weight.unwrap_or(0.65).clamp(0.0, 1.0);
    let raw_sem_w = req.semantic_weight.unwrap_or(0.35).clamp(0.0, 1.0);
    let weight_sum = raw_bm25_w + raw_sem_w;
    let (bm25_w, sem_w) = if weight_sum > 1e-9 {
        (raw_bm25_w / weight_sum, raw_sem_w / weight_sum)
    } else {
        (0.65, 0.35)
    };

    let query_terms: Vec<String> = {
        let mut seen = HashSet::new();
        let mut list = Vec::new();
        for (term, _, _) in extract_multilingual_terms(query_text) {
            if seen.insert(term.clone()) {
                list.push(term);
                if list.len() >= MAX_QUERY_TERMS {
                    break;
                }
            }
        }
        list
    };
    if query_terms.is_empty() {
        return Ok(HybridSearchResponse { hits: Vec::new() });
    }

    let mut guard = cache()
        .lock()
        .map_err(|_| "NLP index cache lock poisoned".to_string())?;
    let entry = guard.get_or_open(&path)?;
    let fields = entry.fields;
    let searcher = entry.reader.searcher();

    let mut should_clauses: Vec<(Occur, Box<dyn Query>)> = Vec::new();
    for term in &query_terms {
        let title_q: Box<dyn Query> = Box::new(BoostQuery::new(
            Box::new(TermQuery::new(
                Term::from_field_text(fields.title, term),
                IndexRecordOption::WithFreqs,
            )),
            2.5,
        ));
        let body_q: Box<dyn Query> = Box::new(TermQuery::new(
            Term::from_field_text(fields.body, term),
            IndexRecordOption::WithFreqs,
        ));
        let tags_q: Box<dyn Query> = Box::new(BoostQuery::new(
            Box::new(TermQuery::new(
                Term::from_field_text(fields.tags, term),
                IndexRecordOption::WithFreqs,
            )),
            1.2,
        ));
        should_clauses.push((Occur::Should, title_q));
        should_clauses.push((Occur::Should, body_q));
        should_clauses.push((Occur::Should, tags_q));
    }

    let mut root_clauses: Vec<(Occur, Box<dyn Query>)> =
        vec![(Occur::Must, Box::new(BooleanQuery::new(should_clauses)))];

    let filter_tag_norm = req
        .filter_tag
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|s| s.to_lowercase());
    if let Some(ref tag) = filter_tag_norm {
        root_clauses.push((
            Occur::Must,
            Box::new(TermQuery::new(
                Term::from_field_text(fields.tags, tag),
                IndexRecordOption::Basic,
            )),
        ));
    }

    let bm25_query = BooleanQuery::new(root_clauses);
    let candidate_cap = (limit * 4).clamp(40, 200);
    let top_docs = searcher
        .search(&bm25_query, &TopDocs::with_limit(candidate_cap).order_by_score())
        .map_err(|e| format!("Tantivy BM25 search error: {e}"))?;

    let mut candidates: HashMap<String, (f64, String, String, String)> = HashMap::new();
    for (score, addr) in top_docs {
        let Ok(doc) = searcher.doc::<TantivyDocument>(addr) else {
            continue;
        };
        let id = first_str_field(&doc, fields.id);
        if id.is_empty() {
            continue;
        }
        let title = first_str_field(&doc, fields.title);
        let body = first_str_field(&doc, fields.body);
        let tags = first_str_field(&doc, fields.tags);
        candidates.insert(id, (f64::from(score), title, body, tags));
    }

    // For compact personal/project memory indexes, also evaluate semantic similarity across
    // stored docs if BM25 recalled fewer than `limit` items (helps CJK abbreviations / fuzzy recall).
    if candidates.len() < limit && (searcher.num_docs() as usize) <= SEMANTIC_FALLBACK_SCAN_CAP {
        if let Ok(all_docs) = searcher.search(
            &AllQuery,
            &TopDocs::with_limit(SEMANTIC_FALLBACK_SCAN_CAP).order_by_score(),
        ) {
            for (_, addr) in all_docs {
                let Ok(doc) = searcher.doc::<TantivyDocument>(addr) else {
                    continue;
                };
                let id = first_str_field(&doc, fields.id);
                if id.is_empty() || candidates.contains_key(&id) {
                    continue;
                }
                let tags = first_str_field(&doc, fields.tags);
                if let Some(ref required_tag) = filter_tag_norm {
                    if !tags.to_lowercase().contains(required_tag) {
                        continue;
                    }
                }
                let title = first_str_field(&doc, fields.title);
                let body = first_str_field(&doc, fields.body);
                candidates.insert(id, (0.0, title, body, tags));
            }
        }
    }

    let query_vec = build_semantic_vector(query_text, "", "");
    let mut hits: Vec<HybridSearchHit> = Vec::with_capacity(candidates.len());

    for (id, (bm25_score, title, body, tags)) in candidates {
        let doc_vec = build_semantic_vector(&title, &body, &tags);
        let semantic_score = cosine_similarity(&query_vec, &doc_vec);
        if bm25_score <= 0.0 && semantic_score < MIN_PURE_SEMANTIC_SCORE {
            continue;
        }
        let bm25_norm = if bm25_score > 0.0 {
            bm25_score / (bm25_score + 2.0)
        } else {
            0.0
        };
        let combined = bm25_w * bm25_norm + sem_w * semantic_score;
        if combined.is_finite() && combined > 0.0 {
            hits.push(HybridSearchHit {
                id,
                score: combined,
                bm25_score,
                semantic_score,
                title,
                tags,
            });
        }
    }

    hits.sort_by(|a, b| b.score.total_cmp(&a.score).then_with(|| a.id.cmp(&b.id)));
    hits.truncate(limit);
    Ok(HybridSearchResponse { hits })
}

#[cfg(test)]
pub(crate) fn cached_index_count() -> usize {
    cache().lock().map(|g| g.len()).unwrap_or(0)
}
