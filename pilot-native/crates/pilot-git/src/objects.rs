use flate2::read::ZlibDecoder;
use sha1_smol::Sha1;
use std::collections::HashMap;
use std::fs::{self, File};
use std::io::{BufReader, Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};

pub const MAX_OBJECT_BYTES: usize = 16 * 1024 * 1024;
const MAX_DELTA_DEPTH: usize = 64;
const MAX_PACK_FILES: usize = 128;
const MAX_IDX_BYTES: u64 = 128 * 1024 * 1024;
const MAX_TREE_DEPTH: usize = 64;
const MAX_TREE_ENTRIES: usize = 200_000;
const MAX_BLOB_HASH_FILE_BYTES: u64 = 64 * 1024 * 1024;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ObjectKind {
    Commit,
    Tree,
    Blob,
    Tag,
}

#[derive(Clone, Debug)]
pub struct GitObject {
    pub kind: ObjectKind,
    pub data: Vec<u8>,
}

#[derive(Clone, Debug)]
pub struct ParsedCommit {
    pub oid: [u8; 20],
    pub tree: [u8; 20],
    pub parents: Vec<[u8; 20]>,
    pub author_name: String,
    pub author_email: String,
    pub author_timestamp: i64,
    pub author_tz: String,
    pub committer_timestamp: i64,
    pub subject: String,
}

#[derive(Clone, Debug)]
pub struct TreeEntry {
    pub mode: u32,
    pub name: String,
    pub oid: [u8; 20],
}

struct PackIndex {
    idx_bytes: Vec<u8>,
    pack_path: PathBuf,
    total_objects: usize,
    fanout: [u32; 256],
}

pub struct ObjectStore {
    objects_dir: PathBuf,
    packs: Vec<PackIndex>,
    packs_loaded: bool,
}

impl ObjectStore {
    pub fn open(common_dir: &Path) -> Self {
        Self {
            objects_dir: common_dir.join("objects"),
            packs: Vec::new(),
            packs_loaded: false,
        }
    }

    pub fn read_object(&mut self, oid: &[u8; 20]) -> Result<GitObject, String> {
        self.read_object_depth(oid, 0)
    }

    fn read_object_depth(&mut self, oid: &[u8; 20], depth: usize) -> Result<GitObject, String> {
        if depth > MAX_DELTA_DEPTH {
            return Err("Pack delta recursion depth exceeds safety limit".to_string());
        }
        if let Some(obj) = self.read_loose(oid)? {
            return Ok(obj);
        }
        self.ensure_packs_loaded();
        self.read_packed(oid, depth)
    }

    pub fn read_commit(&mut self, oid: &[u8; 20]) -> Result<ParsedCommit, String> {
        let obj = self.read_object(oid)?;
        if obj.kind != ObjectKind::Commit {
            return Err("Expected commit object".to_string());
        }
        parse_commit(*oid, &obj.data)
    }

    pub fn read_tree_flat(
        &mut self,
        tree_oid: &[u8; 20],
    ) -> Result<HashMap<String, ([u8; 20], u32)>, String> {
        let mut out = HashMap::new();
        self.walk_tree(tree_oid, "", 0, &mut out)?;
        Ok(out)
    }

    fn walk_tree(
        &mut self,
        tree_oid: &[u8; 20],
        prefix: &str,
        depth: usize,
        out: &mut HashMap<String, ([u8; 20], u32)>,
    ) -> Result<(), String> {
        if depth > MAX_TREE_DEPTH {
            return Err("Git tree nesting depth exceeds safety limit".to_string());
        }
        let obj = self.read_object(tree_oid)?;
        if obj.kind != ObjectKind::Tree {
            return Err("Expected tree object".to_string());
        }
        let entries = parse_tree(&obj.data)?;
        for entry in entries {
            if out.len() >= MAX_TREE_ENTRIES {
                return Err("Git tree entry count exceeds safety limit".to_string());
            }
            let full = if prefix.is_empty() {
                entry.name
            } else {
                format!("{prefix}/{}", entry.name)
            };
            if entry.mode == 0o040000 {
                self.walk_tree(&entry.oid, &full, depth + 1, out)?;
            } else {
                out.insert(full, (entry.oid, entry.mode));
            }
        }
        Ok(())
    }

    fn read_loose(&self, oid: &[u8; 20]) -> Result<Option<GitObject>, String> {
        let hex = hex_encode(oid);
        let path = self.objects_dir.join(&hex[0..2]).join(&hex[2..]);
        let Ok(file) = File::open(&path) else {
            return Ok(None);
        };
        let mut decoder = ZlibDecoder::new(BufReader::new(file));
        let mut raw = Vec::new();
        let limit = (MAX_OBJECT_BYTES + 64) as u64;
        decoder
            .by_ref()
            .take(limit + 1)
            .read_to_end(&mut raw)
            .map_err(|e| format!("Failed to inflate loose object {hex}: {e}"))?;
        if raw.len() as u64 > limit {
            return Err(format!("Loose object {hex} exceeds size limit"));
        }
        let Some(nul) = raw.iter().position(|&b| b == 0) else {
            return Err(format!("Malformed loose object header {hex}"));
        };
        let header = std::str::from_utf8(&raw[..nul])
            .map_err(|_| format!("Invalid UTF-8 loose object header {hex}"))?;
        let (kind_str, size_str) = header
            .split_once(' ')
            .ok_or_else(|| format!("Malformed loose object header {hex}"))?;
        let kind = match kind_str {
            "commit" => ObjectKind::Commit,
            "tree" => ObjectKind::Tree,
            "blob" => ObjectKind::Blob,
            "tag" => ObjectKind::Tag,
            other => return Err(format!("Unsupported object type {other}")),
        };
        let expected_size: usize = size_str
            .parse()
            .map_err(|_| format!("Invalid loose object size {size_str}"))?;
        let payload = raw[nul + 1..].to_vec();
        if payload.len() != expected_size {
            return Err(format!("Loose object {hex} size mismatch"));
        }
        Ok(Some(GitObject { kind, data: payload }))
    }

    fn ensure_packs_loaded(&mut self) {
        if self.packs_loaded {
            return;
        }
        self.packs_loaded = true;
        let pack_dir = self.objects_dir.join("pack");
        let Ok(entries) = fs::read_dir(&pack_dir) else {
            return;
        };
        let mut idx_paths: Vec<PathBuf> = entries
            .flatten()
            .map(|e| e.path())
            .filter(|p| p.extension().and_then(|s| s.to_str()) == Some("idx"))
            .collect();
        idx_paths.sort();
        idx_paths.truncate(MAX_PACK_FILES);

        for idx_path in idx_paths {
            let pack_path = idx_path.with_extension("pack");
            if !pack_path.is_file() {
                continue;
            }
            let Ok(meta) = fs::metadata(&idx_path) else {
                continue;
            };
            if meta.len() > MAX_IDX_BYTES || meta.len() < 8 + 256 * 4 + 40 {
                continue;
            }
            let Ok(idx_bytes) = fs::read(&idx_path) else {
                continue;
            };
            if let Some(pack_idx) = parse_pack_index(idx_bytes, pack_path) {
                self.packs.push(pack_idx);
            }
        }
    }

    fn read_packed(&self, oid: &[u8; 20], depth: usize) -> Result<GitObject, String> {
        if depth > MAX_DELTA_DEPTH {
            return Err("Pack delta recursion depth exceeds safety limit".to_string());
        }
        for pack in &self.packs {
            if let Some(offset) = pack.find_offset(oid) {
                return self.read_pack_entry(&pack.pack_path, offset, depth);
            }
        }
        Err(format!("Git object not found: {}", hex_encode(oid)))
    }

    fn read_pack_entry(
        &self,
        pack_path: &Path,
        offset: u64,
        depth: usize,
    ) -> Result<GitObject, String> {
        if depth > MAX_DELTA_DEPTH {
            return Err("Pack delta recursion depth exceeds safety limit".to_string());
        }
        let mut file = File::open(pack_path)
            .map_err(|e| format!("Failed to open packfile {}: {e}", pack_path.display()))?;
        file.seek(SeekFrom::Start(offset))
            .map_err(|e| format!("Failed to seek packfile: {e}"))?;
        let mut reader = BufReader::new(file);

        let mut first = [0u8; 1];
        reader
            .read_exact(&mut first)
            .map_err(|e| format!("Failed to read pack entry header: {e}"))?;
        let obj_type = (first[0] >> 4) & 0x07;
        let mut size: usize = (first[0] & 0x0f) as usize;
        let mut shift = 4u32;
        let mut cur = first[0];
        while (cur & 0x80) != 0 {
            if shift >= 60 {
                return Err("Pack entry size varint overflow".to_string());
            }
            let mut next = [0u8; 1];
            reader
                .read_exact(&mut next)
                .map_err(|e| format!("Truncated pack entry header: {e}"))?;
            cur = next[0];
            size = size
                .checked_add(((cur & 0x7f) as usize).checked_shl(shift).ok_or("Pack size overflow")?)
                .ok_or("Pack size overflow")?;
            shift += 7;
        }
        if size > MAX_OBJECT_BYTES {
            return Err("Packed Git object exceeds size limit".to_string());
        }

        match obj_type {
            1..=4 => {
                let kind = match obj_type {
                    1 => ObjectKind::Commit,
                    2 => ObjectKind::Tree,
                    3 => ObjectKind::Blob,
                    _ => ObjectKind::Tag,
                };
                let data = inflate_bounded(&mut reader, size)?;
                Ok(GitObject { kind, data })
            }
            6 => {
                // OBJ_OFS_DELTA
                let mut byte = [0u8; 1];
                reader
                    .read_exact(&mut byte)
                    .map_err(|e| format!("Truncated ofs-delta offset: {e}"))?;
                let mut neg_off: u64 = (byte[0] & 0x7f) as u64;
                while (byte[0] & 0x80) != 0 {
                    reader
                        .read_exact(&mut byte)
                        .map_err(|e| format!("Truncated ofs-delta offset: {e}"))?;
                    neg_off = neg_off
                        .checked_add(1)
                        .and_then(|v| v.checked_shl(7))
                        .map(|v| v | (byte[0] & 0x7f) as u64)
                        .ok_or("Ofs-delta offset overflow")?;
                }
                let base_offset = offset
                    .checked_sub(neg_off)
                    .ok_or("Ofs-delta base offset underflow")?;
                let delta = inflate_bounded(&mut reader, size)?;
                let base = self.read_pack_entry(pack_path, base_offset, depth + 1)?;
                let data = apply_git_delta(&base.data, &delta)?;
                Ok(GitObject {
                    kind: base.kind,
                    data,
                })
            }
            7 => {
                // OBJ_REF_DELTA: base object may live in loose objects or another packfile
                let mut base_oid = [0u8; 20];
                reader
                    .read_exact(&mut base_oid)
                    .map_err(|e| format!("Truncated ref-delta oid: {e}"))?;
                let delta = inflate_bounded(&mut reader, size)?;
                let base = match self.read_loose(&base_oid)? {
                    Some(obj) => obj,
                    None => self.read_packed(&base_oid, depth + 1)?,
                };
                let data = apply_git_delta(&base.data, &delta)?;
                Ok(GitObject {
                    kind: base.kind,
                    data,
                })
            }
            other => Err(format!("Unsupported pack object type {other}")),
        }
    }
}

fn inflate_bounded<R: Read>(reader: &mut R, expected_size: usize) -> Result<Vec<u8>, String> {
    let mut decoder = ZlibDecoder::new(reader);
    let mut out = Vec::with_capacity(expected_size.min(64 * 1024));
    let limit = (MAX_OBJECT_BYTES as u64) + 1;
    decoder
        .by_ref()
        .take(limit)
        .read_to_end(&mut out)
        .map_err(|e| format!("Pack zlib inflate error: {e}"))?;
    if out.len() > MAX_OBJECT_BYTES {
        return Err("Inflated pack object exceeds size limit".to_string());
    }
    Ok(out)
}

fn read_delta_varint(delta: &[u8], pos: &mut usize) -> Result<usize, String> {
    let mut val = 0usize;
    let mut shift = 0u32;
    loop {
        let b = *delta.get(*pos).ok_or("Truncated delta size varint")?;
        *pos += 1;
        if shift >= 56 {
            return Err("Delta size varint overflow".to_string());
        }
        val |= ((b & 0x7f) as usize) << shift;
        if (b & 0x80) == 0 {
            return Ok(val);
        }
        shift += 7;
    }
}

fn apply_git_delta(base: &[u8], delta: &[u8]) -> Result<Vec<u8>, String> {
    let mut pos = 0usize;
    let src_size = read_delta_varint(delta, &mut pos)?;
    if src_size != base.len() {
        return Err("Git delta source size mismatch".to_string());
    }
    let dst_size = read_delta_varint(delta, &mut pos)?;
    if dst_size > MAX_OBJECT_BYTES {
        return Err("Git delta target exceeds size limit".to_string());
    }
    let mut out = Vec::with_capacity(dst_size.min(256 * 1024));
    while pos < delta.len() {
        let cmd = delta[pos];
        pos += 1;
        if (cmd & 0x80) != 0 {
            let mut cp_off = 0usize;
            let mut cp_size = 0usize;
            if (cmd & 0x01) != 0 {
                cp_off |= *delta.get(pos).ok_or("Truncated delta copy")? as usize;
                pos += 1;
            }
            if (cmd & 0x02) != 0 {
                cp_off |= (*delta.get(pos).ok_or("Truncated delta copy")? as usize) << 8;
                pos += 1;
            }
            if (cmd & 0x04) != 0 {
                cp_off |= (*delta.get(pos).ok_or("Truncated delta copy")? as usize) << 16;
                pos += 1;
            }
            if (cmd & 0x08) != 0 {
                cp_off |= (*delta.get(pos).ok_or("Truncated delta copy")? as usize) << 24;
                pos += 1;
            }
            if (cmd & 0x10) != 0 {
                cp_size |= *delta.get(pos).ok_or("Truncated delta copy")? as usize;
                pos += 1;
            }
            if (cmd & 0x20) != 0 {
                cp_size |= (*delta.get(pos).ok_or("Truncated delta copy")? as usize) << 8;
                pos += 1;
            }
            if (cmd & 0x40) != 0 {
                cp_size |= (*delta.get(pos).ok_or("Truncated delta copy")? as usize) << 16;
                pos += 1;
            }
            if cp_size == 0 {
                cp_size = 0x10000;
            }
            let end = cp_off
                .checked_add(cp_size)
                .ok_or("Delta copy range overflow")?;
            let slice = base.get(cp_off..end).ok_or("Delta copy out of bounds")?;
            if out.len().saturating_add(slice.len()) > MAX_OBJECT_BYTES {
                return Err("Delta output exceeds safety limit".to_string());
            }
            out.extend_from_slice(slice);
        } else if cmd != 0 {
            let len = cmd as usize;
            let end = pos.checked_add(len).ok_or("Delta insert overflow")?;
            let slice = delta.get(pos..end).ok_or("Delta insert out of bounds")?;
            pos = end;
            if out.len().saturating_add(slice.len()) > MAX_OBJECT_BYTES {
                return Err("Delta output exceeds safety limit".to_string());
            }
            out.extend_from_slice(slice);
        } else {
            return Err("Invalid zero opcode in Git delta".to_string());
        }
    }
    if out.len() != dst_size {
        return Err("Git delta result size mismatch".to_string());
    }
    Ok(out)
}

fn parse_pack_index(idx_bytes: Vec<u8>, pack_path: PathBuf) -> Option<PackIndex> {
    if idx_bytes.len() < 8 + 256 * 4 + 40 {
        return None;
    }
    if &idx_bytes[0..4] != b"\xfftOc" {
        return None;
    }
    let version = u32::from_be_bytes(idx_bytes[4..8].try_into().ok()?);
    if version != 2 {
        return None;
    }
    let mut fanout = [0u32; 256];
    for (i, slot) in fanout.iter_mut().enumerate() {
        let off = 8 + i * 4;
        *slot = u32::from_be_bytes(idx_bytes[off..off + 4].try_into().ok()?);
    }
    let total_objects = fanout[255] as usize;
    let min_len = 8usize
        .checked_add(256 * 4)?
        .checked_add(total_objects.checked_mul(28)?)?
        .checked_add(40)?;
    if idx_bytes.len() < min_len {
        return None;
    }
    Some(PackIndex {
        idx_bytes,
        pack_path,
        total_objects,
        fanout,
    })
}

impl PackIndex {
    fn find_offset(&self, oid: &[u8; 20]) -> Option<u64> {
        let first = oid[0] as usize;
        let lo = if first == 0 {
            0usize
        } else {
            self.fanout[first - 1] as usize
        };
        let hi = self.fanout[first] as usize;
        if lo >= hi || hi > self.total_objects {
            return None;
        }
        let oid_table_start = 8 + 256 * 4;
        let mut left = lo;
        let mut right = hi;
        while left < right {
            let mid = left + (right - left) / 2;
            let pos = oid_table_start + mid * 20;
            let cand = &self.idx_bytes[pos..pos + 20];
            match cand.cmp(oid.as_slice()) {
                std::cmp::Ordering::Equal => {
                    let crc_table_start = oid_table_start + self.total_objects * 20;
                    let off32_table_start = crc_table_start + self.total_objects * 4;
                    let off32_pos = off32_table_start + mid * 4;
                    let raw32 = u32::from_be_bytes(
                        self.idx_bytes.get(off32_pos..off32_pos + 4)?.try_into().ok()?,
                    );
                    if (raw32 & 0x8000_0000) == 0 {
                        return Some(raw32 as u64);
                    }
                    let idx64 = (raw32 & 0x7fff_ffff) as usize;
                    let off64_table_start = off32_table_start + self.total_objects * 4;
                    let off64_pos = off64_table_start.checked_add(idx64.checked_mul(8)?)?;
                    let raw64 = u64::from_be_bytes(
                        self.idx_bytes.get(off64_pos..off64_pos + 8)?.try_into().ok()?,
                    );
                    return Some(raw64);
                }
                std::cmp::Ordering::Less => left = mid + 1,
                std::cmp::Ordering::Greater => right = mid,
            }
        }
        None
    }
}

pub fn parse_tree(data: &[u8]) -> Result<Vec<TreeEntry>, String> {
    let mut entries = Vec::new();
    let mut pos = 0usize;
    while pos < data.len() {
        let space = data[pos..]
            .iter()
            .position(|&b| b == b' ')
            .ok_or("Malformed tree entry mode")?;
        let mode_str = std::str::from_utf8(&data[pos..pos + space])
            .map_err(|_| "Invalid UTF-8 tree mode")?;
        let mode = u32::from_str_radix(mode_str, 8)
            .map_err(|_| format!("Invalid octal tree mode {mode_str}"))?;
        pos += space + 1;
        let nul = data[pos..]
            .iter()
            .position(|&b| b == 0)
            .ok_or("Malformed tree entry name")?;
        let name = String::from_utf8_lossy(&data[pos..pos + nul]).into_owned();
        pos += nul + 1;
        let oid_end = pos.checked_add(20).ok_or("Tree oid overflow")?;
        let oid: [u8; 20] = data
            .get(pos..oid_end)
            .ok_or("Truncated tree entry oid")?
            .try_into()
            .map_err(|_| "Invalid tree oid")?;
        pos = oid_end;
        entries.push(TreeEntry { mode, name, oid });
    }
    Ok(entries)
}

pub fn parse_commit(oid: [u8; 20], data: &[u8]) -> Result<ParsedCommit, String> {
    let text = String::from_utf8_lossy(data);
    let (header_block, body) = match text.find("\n\n") {
        Some(idx) => (&text[..idx], &text[idx + 2..]),
        None => (text.as_ref(), ""),
    };
    let mut tree = [0u8; 20];
    let mut has_tree = false;
    let mut parents = Vec::new();
    let mut author_name = String::new();
    let mut author_email = String::new();
    let mut author_timestamp = 0i64;
    let mut author_tz = "+0000".to_string();
    let mut committer_timestamp = 0i64;

    for line in header_block.lines() {
        if let Some(rest) = line.strip_prefix("tree ") {
            if let Some(parsed) = hex_decode_20(rest.trim()) {
                tree = parsed;
                has_tree = true;
            }
        } else if let Some(rest) = line.strip_prefix("parent ") {
            if let Some(parsed) = hex_decode_20(rest.trim()) {
                parents.push(parsed);
            }
        } else if let Some(rest) = line.strip_prefix("author ") {
            let (name, email, ts, tz) = parse_ident(rest);
            author_name = name;
            author_email = email;
            author_timestamp = ts;
            author_tz = tz;
        } else if let Some(rest) = line.strip_prefix("committer ") {
            let (_, _, ts, _) = parse_ident(rest);
            committer_timestamp = ts;
        }
    }
    if !has_tree {
        return Err("Commit missing tree header".to_string());
    }
    if committer_timestamp == 0 {
        committer_timestamp = author_timestamp;
    }
    let subject = body
        .lines()
        .next()
        .unwrap_or("")
        .trim_end_matches('\r')
        .to_string();

    Ok(ParsedCommit {
        oid,
        tree,
        parents,
        author_name,
        author_email,
        author_timestamp,
        author_tz,
        committer_timestamp,
        subject,
    })
}

fn parse_ident(raw: &str) -> (String, String, i64, String) {
    let Some(lt) = raw.rfind('<') else {
        return (raw.trim().to_string(), String::new(), 0, "+0000".to_string());
    };
    let Some(gt_rel) = raw[lt..].find('>') else {
        return (raw.trim().to_string(), String::new(), 0, "+0000".to_string());
    };
    let gt = lt + gt_rel;
    let name = raw[..lt].trim().to_string();
    let email = raw[lt + 1..gt].trim().to_string();
    let tail = raw[gt + 1..].trim();
    let mut parts = tail.split_whitespace();
    let ts = parts
        .next()
        .and_then(|s| s.parse::<i64>().ok())
        .unwrap_or(0);
    let tz = parts.next().unwrap_or("+0000").to_string();
    (name, email, ts, tz)
}

pub fn format_iso8601(unix_secs: i64, tz: &str) -> String {
    let (tz_offset_secs, tz_formatted) = parse_tz_offset(tz);
    let local_secs = unix_secs.saturating_add(tz_offset_secs);
    let days = local_secs.div_euclid(86_400);
    let secs_of_day = local_secs.rem_euclid(86_400);
    let hour = secs_of_day / 3600;
    let minute = (secs_of_day % 3600) / 60;
    let second = secs_of_day % 60;
    let (year, month, day) = civil_from_days(days);
    format!("{year:04}-{month:02}-{day:02}T{hour:02}:{minute:02}:{second:02}{tz_formatted}")
}

fn parse_tz_offset(tz: &str) -> (i64, String) {
    let trimmed = tz.trim();
    let bytes = trimmed.as_bytes();
    if bytes.len() == 5 && (bytes[0] == b'+' || bytes[0] == b'-') {
        if let (Ok(hh), Ok(mm)) = (trimmed[1..3].parse::<i64>(), trimmed[3..5].parse::<i64>()) {
            if hh <= 23 && mm <= 59 {
                let sign = if bytes[0] == b'-' { -1 } else { 1 };
                let secs = sign * (hh * 3600 + mm * 60);
                let fmt = format!("{}{:02}:{:02}", bytes[0] as char, hh, mm);
                return (secs, fmt);
            }
        }
    }
    (0, "+00:00".to_string())
}

/// Howard Hinnant's civil-from-days algorithm (UTC epoch 1970-01-01 = day 0).
fn civil_from_days(days: i64) -> (i64, u32, u32) {
    let z = days + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = (z - era * 146_097) as u64;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe as i64 + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let m = (if mp < 10 { mp + 3 } else { mp - 9 }) as u32;
    let year = y + i64::from(m <= 2);
    (year, m, d)
}

fn read_file_bounded(path: &Path, max_bytes: u64) -> Result<Vec<u8>, String> {
    let file = File::open(path).map_err(|e| format!("Failed to open {}: {e}", path.display()))?;
    let mut out = Vec::new();
    file.take(max_bytes.saturating_add(1))
        .read_to_end(&mut out)
        .map_err(|e| format!("Failed to read {}: {e}", path.display()))?;
    if out.len() as u64 > max_bytes {
        return Err("File exceeds blob hashing safety limit".to_string());
    }
    Ok(out)
}

pub fn git_blob_sha1_file(path: &Path) -> Result<[u8; 20], String> {
    let meta = fs::metadata(path).map_err(|e| format!("Failed to stat {}: {e}", path.display()))?;
    if meta.len() > MAX_BLOB_HASH_FILE_BYTES {
        return Err("File exceeds blob hashing safety limit".to_string());
    }
    let mut file = File::open(path).map_err(|e| format!("Failed to open {}: {e}", path.display()))?;
    let mut hasher = Sha1::new();
    let header = format!("blob {}\0", meta.len());
    hasher.update(header.as_bytes());
    let mut buf = [0u8; 32 * 1024];
    let mut total = 0u64;
    loop {
        let n = file
            .read(&mut buf)
            .map_err(|e| format!("Failed to read {}: {e}", path.display()))?;
        if n == 0 {
            break;
        }
        total += n as u64;
        if total > meta.len() {
            // File grew concurrently; re-hash cleanly via strictly bounded read.
            let full = read_file_bounded(path, MAX_BLOB_HASH_FILE_BYTES)?;
            return Ok(git_blob_sha1_bytes(&full));
        }
        hasher.update(&buf[..n]);
    }
    if total != meta.len() {
        let full = read_file_bounded(path, MAX_BLOB_HASH_FILE_BYTES)?;
        return Ok(git_blob_sha1_bytes(&full));
    }
    Ok(hasher.digest().bytes())
}

pub fn git_blob_sha1_bytes(bytes: &[u8]) -> [u8; 20] {
    let mut hasher = Sha1::new();
    let header = format!("blob {}\0", bytes.len());
    hasher.update(header.as_bytes());
    hasher.update(bytes);
    hasher.digest().bytes()
}

pub fn hex_encode(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push(HEX[(b >> 4) as usize] as char);
        out.push(HEX[(b & 0x0f) as usize] as char);
    }
    out
}

pub fn hex_decode_20(hex: &str) -> Option<[u8; 20]> {
    let s = hex.trim();
    if s.len() != 40 {
        return None;
    }
    let mut out = [0u8; 20];
    let bytes = s.as_bytes();
    for i in 0..20 {
        let hi = hex_nibble(bytes[i * 2])?;
        let lo = hex_nibble(bytes[i * 2 + 1])?;
        out[i] = (hi << 4) | lo;
    }
    Some(out)
}

fn hex_nibble(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn read_file_bounded_rejects_oversized_files_without_unbounded_read() {
        let p = std::env::temp_dir().join(format!("pilot-git-bounded-{}.bin", std::process::id()));
        fs::write(&p, vec![b'a'; 64]).unwrap();
        assert_eq!(read_file_bounded(&p, 64).unwrap().len(), 64);
        assert!(read_file_bounded(&p, 63).is_err());
        let _ = fs::remove_file(&p);
    }
}
