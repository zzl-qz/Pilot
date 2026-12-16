mod fonts;
mod markup;
mod world;

use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine;
use serde::{Deserialize, Serialize};
use typst::utils::Scalar;
use typst_layout::PagedDocument;
use typst_pdf::PdfOptions;
use typst_render::RenderOptions;

use crate::fonts::resolve_fonts;
use crate::markup::build_typst_source;
use crate::world::SandboxedWorld;

const MAX_INPUT_BYTES: usize = 2 * 1024 * 1024;
const MAX_BLOCKS: usize = 2_000;
const MAX_SECTIONS: usize = 500;
const MAX_TABLE_ROWS: usize = 1_000;
const MAX_TABLE_COLS: usize = 32;
const MAX_TABLE_CELLS: usize = 10_000;
const MAX_PAGES: usize = 100;
const MAX_PDF_BYTES: usize = 32 * 1024 * 1024;
const MAX_PNG_PAGES: usize = 4;
const DEFAULT_MARGIN_MM: f64 = 20.0;
const MIN_MARGIN_MM: f64 = 8.0;
const MAX_MARGIN_MM: f64 = 50.0;
const DEFAULT_PNG_DPI: f32 = 110.0;
const MIN_PNG_DPI: f32 = 72.0;
const MAX_PNG_DPI: f32 = 150.0;

#[derive(Debug, Clone, Deserialize, Default)]
pub struct RenderDocumentRequest {
    #[serde(default)]
    pub title: Option<String>,
    #[serde(default)]
    pub subtitle: Option<String>,
    #[serde(default)]
    pub author: Option<String>,
    #[serde(default)]
    pub markdown: Option<String>,
    #[serde(default)]
    pub sections: Vec<Section>,
    #[serde(default)]
    pub blocks: Vec<DocBlock>,
    #[serde(default, alias = "pageSize")]
    pub page_size: Option<String>,
    #[serde(default, alias = "marginMm")]
    pub margin_mm: Option<f64>,
    #[serde(default)]
    pub toc: Option<bool>,
    #[serde(default)]
    pub header: Option<String>,
    #[serde(default)]
    pub footer: Option<String>,
    #[serde(default, alias = "fontPaths")]
    pub font_paths: Vec<String>,
    #[serde(default, alias = "renderPngPages")]
    pub render_png_pages: Option<Vec<u32>>,
    #[serde(default, alias = "pngDpi")]
    pub png_dpi: Option<f32>,
}

#[derive(Debug, Clone, Deserialize, Default)]
pub struct Section {
    #[serde(default)]
    pub heading: Option<String>,
    #[serde(default)]
    pub level: Option<u8>,
    #[serde(default)]
    pub body: Option<String>,
    #[serde(default)]
    pub markdown: Option<String>,
    #[serde(default)]
    pub blocks: Vec<DocBlock>,
}

#[derive(Debug, Clone, Deserialize, Default)]
pub struct DocBlock {
    #[serde(rename = "type", default)]
    pub block_type: String,
    #[serde(default)]
    pub text: Option<String>,
    #[serde(default)]
    pub level: Option<u8>,
    #[serde(default)]
    pub rows: Vec<Vec<String>>,
    #[serde(default)]
    pub language: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
pub struct RenderedPngPage {
    pub page: u32,
    pub base64: String,
    pub width: u32,
    pub height: u32,
}

#[derive(Debug, Clone, Serialize)]
pub struct RenderDocumentResponse {
    pub pdf_base64: String,
    pub pages: usize,
    pub bytes: usize,
    pub engine: &'static str,
    pub fonts_loaded: Vec<String>,
    pub cjk_ready: bool,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub png_pages: Vec<RenderedPngPage>,
}

#[derive(Debug, Clone, Copy)]
pub struct PageSpec {
    pub width_mm: f64,
    pub height_mm: f64,
    pub margin_mm: f64,
}

pub fn render_document(req: &RenderDocumentRequest) -> Result<RenderDocumentResponse, String> {
    let page = validate_request(req)?;
    let has_cjk = request_contains_cjk(req);
    let resolved_fonts = resolve_fonts(&req.font_paths)?;
    let body_stack = resolved_fonts.body_stack.clone();
    let mono_stack = resolved_fonts.mono_stack.clone();
    let fonts_loaded = resolved_fonts.loaded_families.clone();
    let cjk_ready = resolved_fonts.cjk_ready;

    let typst_source = build_typst_source(req, &page, &body_stack, &mono_stack, has_cjk);
    let world = SandboxedWorld::new(typst_source, resolved_fonts);

    let warned = typst::compile::<PagedDocument>(&world);
    let document = warned.output.map_err(|errors| {
        let joined: Vec<String> = errors
            .iter()
            .take(4)
            .map(|e| e.message.to_string())
            .collect();
        format!("Typst compilation failed: {}", joined.join("; "))
    })?;

    let pages = document.pages().len();
    if pages == 0 {
        return Err("Typst compiled an empty 0-page document".to_string());
    }
    if pages > MAX_PAGES {
        return Err(format!(
            "Document exceeds maximum page limit ({pages} > {MAX_PAGES})"
        ));
    }

    let pdf_bytes = typst_pdf::pdf(&document, &PdfOptions::default()).map_err(|errors| {
        let joined: Vec<String> = errors
            .iter()
            .take(4)
            .map(|e| e.message.to_string())
            .collect();
        format!("Typst PDF export failed: {}", joined.join("; "))
    })?;

    if pdf_bytes.len() > MAX_PDF_BYTES {
        return Err(format!(
            "Generated PDF exceeds maximum size ({} > {MAX_PDF_BYTES} bytes)",
            pdf_bytes.len()
        ));
    }

    let png_pages = render_requested_pngs(&document, req)?;
    let bytes = pdf_bytes.len();
    let pdf_base64 = BASE64.encode(&pdf_bytes);

    Ok(RenderDocumentResponse {
        pdf_base64,
        pages,
        bytes,
        engine: "typst",
        fonts_loaded,
        cjk_ready,
        png_pages,
    })
}

fn render_requested_pngs(
    document: &PagedDocument,
    req: &RenderDocumentRequest,
) -> Result<Vec<RenderedPngPage>, String> {
    let Some(requested) = req.render_png_pages.as_ref() else {
        return Ok(Vec::new());
    };
    if requested.is_empty() {
        return Ok(Vec::new());
    }
    if requested.len() > MAX_PNG_PAGES {
        return Err(format!(
            "Too many PNG preview pages requested (max {MAX_PNG_PAGES})"
        ));
    }
    let dpi = req.png_dpi.unwrap_or(DEFAULT_PNG_DPI);
    if !dpi.is_finite() || !(MIN_PNG_DPI..=MAX_PNG_DPI).contains(&dpi) {
        return Err(format!(
            "png_dpi must be between {MIN_PNG_DPI} and {MAX_PNG_DPI}"
        ));
    }
    let pixel_per_pt = dpi / 72.0;
    let render_opts = RenderOptions {
        pixel_per_pt: Scalar::new(f64::from(pixel_per_pt)),
        render_bleed: false,
    };
    let doc_pages = document.pages();
    let mut rendered = Vec::with_capacity(requested.len());
    for &page_num in requested {
        if page_num == 0 || (page_num as usize) > doc_pages.len() {
            return Err(format!(
                "Requested PNG page {page_num} out of bounds (1..={})",
                doc_pages.len()
            ));
        }
        let page = &doc_pages[(page_num - 1) as usize];
        let pixmap = typst_render::render(page, &render_opts);
        let png_bytes = pixmap
            .encode_png()
            .map_err(|e| format!("PNG encoding failed for page {page_num}: {e}"))?;
        rendered.push(RenderedPngPage {
            page: page_num,
            base64: BASE64.encode(png_bytes),
            width: pixmap.width(),
            height: pixmap.height(),
        });
    }
    Ok(rendered)
}

fn validate_request(req: &RenderDocumentRequest) -> Result<PageSpec, String> {
    let has_title = req.title.as_deref().is_some_and(|s| !s.trim().is_empty());
    let has_md = req
        .markdown
        .as_deref()
        .is_some_and(|s| !s.trim().is_empty());
    let has_blocks = !req.blocks.is_empty();
    let has_sections = !req.sections.is_empty();

    if !has_title && !has_md && !has_blocks && !has_sections {
        return Err(
            "Empty document: provide at least one of title, markdown, sections, or blocks"
                .to_string(),
        );
    }

    if req.sections.len() > MAX_SECTIONS {
        return Err(format!(
            "Too many sections ({} > {MAX_SECTIONS})",
            req.sections.len()
        ));
    }

    let mut total_bytes: usize = 0;
    let mut total_blocks: usize = 0;
    let mut total_cells: usize = 0;

    for s in [
        &req.title,
        &req.subtitle,
        &req.author,
        &req.markdown,
        &req.header,
        &req.footer,
    ]
    .into_iter()
    .flatten()
    {
        total_bytes = total_bytes.saturating_add(s.len());
    }

    validate_blocks(&req.blocks, &mut total_bytes, &mut total_blocks, &mut total_cells)?;
    for section in &req.sections {
        for s in [&section.heading, &section.body, &section.markdown]
            .into_iter()
            .flatten()
        {
            total_bytes = total_bytes.saturating_add(s.len());
        }
        validate_blocks(
            &section.blocks,
            &mut total_bytes,
            &mut total_blocks,
            &mut total_cells,
        )?;
    }

    if total_bytes > MAX_INPUT_BYTES {
        return Err(format!(
            "Document text exceeds {MAX_INPUT_BYTES} byte safety limit"
        ));
    }

    let (width_mm, height_mm) = parse_page_size(req.page_size.as_deref())?;
    let margin_mm = req.margin_mm.unwrap_or(DEFAULT_MARGIN_MM);
    if !margin_mm.is_finite() || !(MIN_MARGIN_MM..=MAX_MARGIN_MM).contains(&margin_mm) {
        return Err(format!(
            "margin_mm must be between {MIN_MARGIN_MM} and {MAX_MARGIN_MM}"
        ));
    }

    Ok(PageSpec {
        width_mm,
        height_mm,
        margin_mm,
    })
}

fn validate_blocks(
    blocks: &[DocBlock],
    total_bytes: &mut usize,
    total_blocks: &mut usize,
    total_cells: &mut usize,
) -> Result<(), String> {
    *total_blocks = total_blocks.saturating_add(blocks.len());
    if *total_blocks > MAX_BLOCKS {
        return Err(format!("Too many blocks ({} > {MAX_BLOCKS})", *total_blocks));
    }
    for block in blocks {
        let kind = block.block_type.trim().to_ascii_lowercase();
        if !matches!(
            kind.as_str(),
            "heading" | "paragraph" | "bullet" | "table" | "code" | "quote" | "blockquote" | "page_break" | "pagebreak"
        ) {
            return Err(format!("Unsupported block type: '{}'", block.block_type));
        }
        if let Some(text) = &block.text {
            *total_bytes = total_bytes.saturating_add(text.len());
        }
        if kind == "table" {
            if block.rows.len() > MAX_TABLE_ROWS {
                return Err(format!(
                    "Table rows exceed limit ({} > {MAX_TABLE_ROWS})",
                    block.rows.len()
                ));
            }
            for row in &block.rows {
                if row.len() > MAX_TABLE_COLS {
                    return Err(format!(
                        "Table columns exceed limit ({} > {MAX_TABLE_COLS})",
                        row.len()
                    ));
                }
                *total_cells = total_cells.saturating_add(row.len());
                if *total_cells > MAX_TABLE_CELLS {
                    return Err(format!(
                        "Total table cells exceed limit ({} > {MAX_TABLE_CELLS})",
                        *total_cells
                    ));
                }
                for cell in row {
                    *total_bytes = total_bytes.saturating_add(cell.len());
                }
            }
        }
    }
    Ok(())
}

fn parse_page_size(raw: Option<&str>) -> Result<(f64, f64), String> {
    let normalized = raw.unwrap_or("a4").trim().to_ascii_lowercase();
    match normalized.as_str() {
        "" | "a4" => Ok((210.0, 297.0)),
        "a4-landscape" | "a4_landscape" => Ok((297.0, 210.0)),
        "letter" => Ok((215.9, 279.4)),
        "letter-landscape" | "letter_landscape" => Ok((279.4, 215.9)),
        "a5" => Ok((148.0, 210.0)),
        "legal" => Ok((215.9, 355.6)),
        other => Err(format!(
            "Unsupported page_size '{other}': expected a4, a4-landscape, letter, a5, or legal"
        )),
    }
}

fn request_contains_cjk(req: &RenderDocumentRequest) -> bool {
    let mut check = |s: &str| s.chars().any(is_cjk_char);
    if req.title.as_deref().is_some_and(&mut check)
        || req.subtitle.as_deref().is_some_and(&mut check)
        || req.author.as_deref().is_some_and(&mut check)
        || req.markdown.as_deref().is_some_and(&mut check)
        || req.header.as_deref().is_some_and(&mut check)
        || req.footer.as_deref().is_some_and(&mut check)
    {
        return true;
    }
    if blocks_contain_cjk(&req.blocks) {
        return true;
    }
    req.sections.iter().any(|s| {
        s.heading.as_deref().is_some_and(contains_cjk)
            || s.body.as_deref().is_some_and(contains_cjk)
            || s.markdown.as_deref().is_some_and(contains_cjk)
            || blocks_contain_cjk(&s.blocks)
    })
}

fn blocks_contain_cjk(blocks: &[DocBlock]) -> bool {
    blocks.iter().any(|b| {
        b.text.as_deref().is_some_and(contains_cjk)
            || b.rows.iter().any(|r| r.iter().any(|c| contains_cjk(c)))
    })
}

fn contains_cjk(s: &str) -> bool {
    s.chars().any(is_cjk_char)
}

fn is_cjk_char(ch: char) -> bool {
    matches!(
        ch as u32,
        0x3000..=0x303F
            | 0x3400..=0x4DBF
            | 0x4E00..=0x9FFF
            | 0xF900..=0xFAFF
            | 0xFF00..=0xFFEF
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn renders_valid_pdf_with_markdown_cjk_tables_code_and_toc() {
        let req = RenderDocumentRequest {
            title: Some("2026 季度技术架构评审报告".to_string()),
            subtitle: Some("Rust 嵌入式 Typst 排版验证".to_string()),
            author: Some("Pilot Engineering".to_string()),
            toc: Some(true),
            page_size: Some("a4".to_string()),
            margin_mm: Some(18.0),
            markdown: Some(
                r#"# 一、核心概览

本文档验证 **中英文混排**、*斜体*、`行内代码` 与 [官方链接](https://typst.app)。

## 1.1 关键指标对比

| 模块 | 原方案 | Rust 原生方案 | 提升 |
| --- | --- | --- | --- |
| PDF 引擎 | PDFBox 手算坐标 | 嵌入式 Typst | 出版级排版 |
| 本地搜索 | Python + SearXNG | Rust 并发元搜索 | 零 Python 依赖 |

## 1.2 示例代码

```rust
fn main() {
    println!("Hello Pilot Typst!");
}
```

> 所有用户输入均经过转义与沙箱隔离，不可触发文件系统读取。

<!-- pagebreak -->

# 二、第二页内容

- 支持多页自动页眉页脚与页码
- 支持跨页重复表头
"#
                .to_string(),
            ),
            render_png_pages: Some(vec![1]),
            ..Default::default()
        };

        let res = render_document(&req).expect("Typst rendering should succeed");
        assert_eq!(res.engine, "typst");
        assert_eq!(res.pages, 2);
        assert!(res.bytes > 500);
        let decoded = BASE64.decode(&res.pdf_base64).expect("valid base64");
        assert!(decoded.starts_with(b"%PDF-"), "output must start with %PDF-");
        assert_eq!(res.png_pages.len(), 1);
        let png = BASE64
            .decode(&res.png_pages[0].base64)
            .expect("valid png base64");
        assert!(png.starts_with(b"\x89PNG\r\n\x1a\n"));
        assert!(res.png_pages[0].width > 100);
    }

    #[test]
    fn renders_structured_blocks_and_sections_and_escapes_typst_injection() {
        let req = RenderDocumentRequest {
            title: Some("Injection #read(\"/etc/passwd\") Test".to_string()),
            blocks: vec![
                DocBlock {
                    block_type: "heading".to_string(),
                    text: Some("Background".to_string()),
                    level: Some(1),
                    ..Default::default()
                },
                DocBlock {
                    block_type: "paragraph".to_string(),
                    text: Some("Raw payload: #read(\"/etc/passwd\") $1+1$ <label> @ref".to_string()),
                    ..Default::default()
                },
                DocBlock {
                    block_type: "table".to_string(),
                    rows: vec![
                        vec!["Item".to_string(), "Value".to_string()],
                        vec!["#eval(\"1+1\")".to_string(), "100".to_string()],
                    ],
                    ..Default::default()
                },
                DocBlock {
                    block_type: "page_break".to_string(),
                    ..Default::default()
                },
                DocBlock {
                    block_type: "paragraph".to_string(),
                    text: Some("Page two content".to_string()),
                    ..Default::default()
                },
            ],
            ..Default::default()
        };

        let res = render_document(&req).expect("escaped directives must render safely");
        assert_eq!(res.pages, 2);
        let decoded = BASE64.decode(&res.pdf_base64).unwrap();
        assert!(decoded.starts_with(b"%PDF-"));
    }

    #[test]
    fn rejects_empty_invalid_and_oversized_inputs_safely() {
        // Empty document
        let empty = RenderDocumentRequest::default();
        assert!(render_document(&empty).is_err());

        // Invalid page size
        let bad_size = RenderDocumentRequest {
            title: Some("Test".to_string()),
            page_size: Some("tabloid-huge".to_string()),
            ..Default::default()
        };
        assert!(render_document(&bad_size).is_err());

        // Invalid margin
        let bad_margin = RenderDocumentRequest {
            title: Some("Test".to_string()),
            margin_mm: Some(999.0),
            ..Default::default()
        };
        assert!(render_document(&bad_margin).is_err());

        // Oversized markdown
        let huge = RenderDocumentRequest {
            markdown: Some("a".repeat(MAX_INPUT_BYTES + 1)),
            ..Default::default()
        };
        assert!(render_document(&huge).is_err());

        // Invalid block type
        let bad_block = RenderDocumentRequest {
            blocks: vec![DocBlock {
                block_type: "script".to_string(),
                text: Some("alert(1)".to_string()),
                ..Default::default()
            }],
            ..Default::default()
        };
        assert!(render_document(&bad_block).is_err());

        // Too many PNG preview pages
        let too_many_pngs = RenderDocumentRequest {
            title: Some("Test".to_string()),
            render_png_pages: Some(vec![1, 2, 3, 4, 5]),
            ..Default::default()
        };
        assert!(render_document(&too_many_pngs).is_err());
    }
}
