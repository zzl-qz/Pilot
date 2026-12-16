use std::collections::BTreeSet;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Arc, OnceLock};

use typst::foundations::Bytes;
use typst::text::{Font, FontBook};

const MAX_CUSTOM_FONTS: usize = 8;
const MAX_FONT_FILE_BYTES: u64 = 96 * 1024 * 1024;

/// Cached base font collection (embedded Typst fallback fonts + discovered system fonts).
pub struct BaseFonts {
    pub book: FontBook,
    pub fonts: Vec<Font>,
    pub cjk_families: Vec<String>,
    pub sans_families: Vec<String>,
    pub mono_families: Vec<String>,
}

static BASE_FONTS: OnceLock<Arc<BaseFonts>> = OnceLock::new();

/// Resolved font set for a single render invocation (base + optional per-request custom fonts).
pub struct ResolvedFonts {
    pub book: FontBook,
    pub fonts: Vec<Font>,
    pub body_stack: Vec<String>,
    pub mono_stack: Vec<String>,
    pub loaded_families: Vec<String>,
    pub cjk_ready: bool,
}

pub fn base_fonts() -> Arc<BaseFonts> {
    Arc::clone(BASE_FONTS.get_or_init(|| Arc::new(build_base_fonts())))
}

pub fn resolve_fonts(custom_paths: &[String]) -> Result<ResolvedFonts, String> {
    if custom_paths.len() > MAX_CUSTOM_FONTS {
        return Err(format!(
            "Too many custom font paths (max {MAX_CUSTOM_FONTS})"
        ));
    }
    let base = base_fonts();
    let mut book = base.book.clone();
    let mut fonts = base.fonts.clone();
    let mut custom_families = Vec::new();
    let mut custom_cjk = false;

    for raw in custom_paths {
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            continue;
        }
        let path = Path::new(trimmed);
        validate_font_path(path)?;
        let loaded = load_font_file(path)?;
        if loaded.is_empty() {
            return Err(format!("No valid font faces found in '{trimmed}'"));
        }
        for font in loaded {
            let family = font.info().family.clone();
            if supports_cjk(&font) {
                custom_cjk = true;
            }
            if !custom_families.contains(&family) {
                custom_families.push(family);
            }
            book.push(font.info().clone());
            fonts.push(font);
        }
    }

    let mut body_stack = Vec::new();
    for fam in &custom_families {
        push_unique(&mut body_stack, fam);
    }
    for fam in &base.cjk_families {
        push_unique(&mut body_stack, fam);
    }
    for fam in &base.sans_families {
        push_unique(&mut body_stack, fam);
    }
    for fallback in ["Libertinus Serif", "New Computer Modern", "DejaVu Sans Mono"] {
        push_unique(&mut body_stack, fallback);
    }

    let mut mono_stack = Vec::new();
    for fam in &base.mono_families {
        push_unique(&mut mono_stack, fam);
    }
    push_unique(&mut mono_stack, "DejaVu Sans Mono");
    for fam in &custom_families {
        push_unique(&mut mono_stack, fam);
    }
    for fam in &base.cjk_families {
        push_unique(&mut mono_stack, fam);
    }

    let mut loaded_set = BTreeSet::new();
    for font in &fonts {
        loaded_set.insert(font.info().family.clone());
    }
    let cjk_ready = custom_cjk || !base.cjk_families.is_empty();

    Ok(ResolvedFonts {
        book,
        fonts,
        body_stack,
        mono_stack,
        loaded_families: loaded_set.into_iter().collect(),
        cjk_ready,
    })
}

fn validate_font_path(path: &Path) -> Result<(), String> {
    let ext = path
        .extension()
        .and_then(|e| e.to_str())
        .map(|s| s.to_ascii_lowercase())
        .unwrap_or_default();
    if !matches!(ext.as_str(), "ttf" | "otf" | "ttc" | "otc") {
        return Err(format!(
            "Unsupported font extension for '{}': expected .ttf/.otf/.ttc",
            path.display()
        ));
    }
    let meta = fs::metadata(path)
        .map_err(|e| format!("Font file '{}' is unreadable: {e}", path.display()))?;
    if !meta.is_file() {
        return Err(format!("Font path '{}' is not a file", path.display()));
    }
    if meta.len() == 0 || meta.len() > MAX_FONT_FILE_BYTES {
        return Err(format!(
            "Font file '{}' size {} bytes outside safety bounds",
            path.display(),
            meta.len()
        ));
    }
    Ok(())
}

fn load_font_file(path: &Path) -> Result<Vec<Font>, String> {
    let meta = fs::metadata(path)
        .map_err(|e| format!("Cannot stat font '{}': {e}", path.display()))?;
    if !meta.is_file() || meta.len() == 0 || meta.len() > MAX_FONT_FILE_BYTES {
        return Ok(Vec::new());
    }
    let data =
        fs::read(path).map_err(|e| format!("Cannot read font '{}': {e}", path.display()))?;
    let bytes = Bytes::new(data);
    Ok(Font::iter(bytes).collect())
}

fn build_base_fonts() -> BaseFonts {
    let mut book = FontBook::new();
    let mut fonts = Vec::new();
    let mut cjk_families = Vec::new();
    let mut sans_families = Vec::new();
    let mut mono_families = Vec::new();

    // 1. Curated cross-platform system CJK, Sans, and Mono fonts (fast bounded scan).
    for (kind, path) in system_font_candidates() {
        if !path.is_file() {
            continue;
        }
        // Only load first working CJK font pack if we already have one to keep cold start snappy.
        if kind == FontKind::Cjk && !cjk_families.is_empty() {
            continue;
        }
        if kind == FontKind::Sans && !sans_families.is_empty() {
            continue;
        }
        if kind == FontKind::Mono && !mono_families.is_empty() {
            continue;
        }
        let Ok(loaded) = load_font_file(&path) else {
            continue;
        };
        for font in loaded {
            let family = font.info().family.clone();
            let is_cjk = supports_cjk(&font);
            book.push(font.info().clone());
            fonts.push(font);
            match kind {
                FontKind::Cjk if is_cjk => push_unique(&mut cjk_families, &family),
                FontKind::Sans => push_unique(&mut sans_families, &family),
                FontKind::Mono => push_unique(&mut mono_families, &family),
                _ => {
                    if is_cjk {
                        push_unique(&mut cjk_families, &family);
                    }
                }
            }
        }
    }

    // 2. Always include embedded typst-assets fonts so pure-ASCII/math/code works on bare containers.
    for data in typst_assets::fonts() {
        let bytes = Bytes::new(data);
        for font in Font::iter(bytes) {
            book.push(font.info().clone());
            fonts.push(font);
        }
    }

    BaseFonts {
        book,
        fonts,
        cjk_families,
        sans_families,
        mono_families,
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum FontKind {
    Cjk,
    Sans,
    Mono,
}

fn system_font_candidates() -> Vec<(FontKind, PathBuf)> {
    let mut out = Vec::new();

    // Windows system fonts via SystemRoot / WINDIR
    let win_root = std::env::var_os("SystemRoot").or_else(|| std::env::var_os("WINDIR"));
    if let Some(root) = win_root {
        let fonts_dir = PathBuf::from(root).join("Fonts");
        for name in [
            "msyh.ttc",
            "msyhbd.ttc",
            "Deng.ttf",
            "simhei.ttf",
            "simsun.ttc",
            "simkai.ttf",
        ] {
            out.push((FontKind::Cjk, fonts_dir.join(name)));
        }
        for name in ["segoeui.ttf", "arial.ttf"] {
            out.push((FontKind::Sans, fonts_dir.join(name)));
        }
        for name in ["consola.ttf", "CascadiaMono.ttf"] {
            out.push((FontKind::Mono, fonts_dir.join(name)));
        }
    }

    // macOS system fonts
    for path in [
        "/System/Library/Fonts/PingFang.ttc",
        "/System/Library/Fonts/Hiragino Sans GB.ttc",
        "/System/Library/Fonts/STHeiti Medium.ttc",
        "/System/Library/Fonts/STHeiti Light.ttc",
        "/System/Library/Fonts/Supplemental/Songti.ttc",
        "/Library/Fonts/Arial Unicode.ttf",
        "/System/Library/Fonts/Supplemental/Arial Unicode.ttf",
    ] {
        out.push((FontKind::Cjk, PathBuf::from(path)));
    }
    for path in [
        "/System/Library/Fonts/HelveticaNeue.ttc",
        "/System/Library/Fonts/Helvetica.ttc",
    ] {
        out.push((FontKind::Sans, PathBuf::from(path)));
    }
    for path in [
        "/System/Library/Fonts/Menlo.ttc",
        "/System/Library/Fonts/Monaco.ttf",
    ] {
        out.push((FontKind::Mono, PathBuf::from(path)));
    }

    // Linux common font directories
    for path in [
        "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc",
        "/usr/share/fonts/noto-cjk/NotoSansCJK-Regular.ttc",
        "/usr/share/fonts/truetype/noto/NotoSansCJK-Regular.ttc",
        "/usr/share/fonts/opentype/noto/NotoSerifCJK-Regular.ttc",
        "/usr/share/fonts/truetype/wqy/wqy-microhei.ttc",
        "/usr/share/fonts/truetype/wqy/wqy-zenhei.ttc",
        "/usr/share/fonts/truetype/arphic/uming.ttc",
    ] {
        out.push((FontKind::Cjk, PathBuf::from(path)));
    }
    for path in [
        "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf",
        "/usr/share/fonts/truetype/liberation/LiberationSans-Regular.ttf",
    ] {
        out.push((FontKind::Sans, PathBuf::from(path)));
    }
    for path in [
        "/usr/share/fonts/truetype/dejavu/DejaVuSansMono.ttf",
        "/usr/share/fonts/truetype/liberation/LiberationMono-Regular.ttf",
    ] {
        out.push((FontKind::Mono, PathBuf::from(path)));
    }

    out
}

/// Checks whether a loaded font face contains common CJK Unified Ideographs.
fn supports_cjk(font: &Font) -> bool {
    let coverage = &font.info().coverage;
    // Check representative common Hanzi ('中', '文', '报', '告')
    ['中', '文', '报', '告']
        .iter()
        .all(|&ch| coverage.contains(ch as u32))
}

fn push_unique(list: &mut Vec<String>, item: &str) {
    if !list.iter().any(|existing| existing == item) {
        list.push(item.to_string());
    }
}
