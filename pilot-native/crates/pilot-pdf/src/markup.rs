use crate::{DocBlock, PageSpec, RenderDocumentRequest, Section};

/// Converts validated document request into publishing-grade Typst markup.
/// All user text is strictly escaped so untrusted inputs cannot inject Typst directives.
pub fn build_typst_source(
    req: &RenderDocumentRequest,
    page: &PageSpec,
    body_fonts: &[String],
    mono_fonts: &[String],
    has_cjk: bool,
) -> String {
    let mut out = String::with_capacity(4096);
    let title = req.title.as_deref().unwrap_or("").trim();
    let subtitle = req.subtitle.as_deref().unwrap_or("").trim();
    let author = req.author.as_deref().unwrap_or("").trim();
    let header_text = req
        .header
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .or_else(|| (!title.is_empty()).then_some(title))
        .unwrap_or("");
    let footer_text = req.footer.as_deref().map(str::trim).unwrap_or("");

    // Document metadata & page layout
    out.push_str("#set document(");
    if !title.is_empty() {
        out.push_str("title: ");
        push_typst_string(&mut out, title);
        out.push_str(", ");
    }
    if !author.is_empty() {
        out.push_str("author: ");
        push_typst_string(&mut out, author);
        out.push_str(", ");
    }
    out.push_str(")\n");

    let header_expr = if header_text.is_empty() {
        "none".to_string()
    } else {
        format!(
            "context if counter(page).get().first() > 1 {{ align(right, text(size: 8.5pt, fill: rgb(\"#64748b\"))[{}]) }}",
            escape_markup(header_text)
        )
    };
    let footer_expr = if footer_text.is_empty() {
        "context align(center, text(size: 8.5pt, fill: rgb(\"#64748b\"))[#counter(page).display(\"1 / 1\", both: true)])".to_string()
    } else {
        format!(
            "context grid(columns: (1fr, auto), text(size: 8.5pt, fill: rgb(\"#64748b\"))[{}], text(size: 8.5pt, fill: rgb(\"#64748b\"))[#counter(page).display(\"1 / 1\", both: true)])",
            escape_markup(footer_text)
        )
    };

    out.push_str(&format!(
        "#set page(\n  width: {}mm,\n  height: {}mm,\n  margin: (top: {:.1}mm, bottom: {:.1}mm, left: {:.1}mm, right: {:.1}mm),\n  header: {},\n  footer: {},\n)\n",
        page.width_mm,
        page.height_mm,
        page.margin_mm,
        page.margin_mm,
        page.margin_mm,
        page.margin_mm,
        header_expr,
        footer_expr,
    ));

    // Font & typography setup
    let font_list = format_font_tuple(body_fonts);
    let mono_list = format_font_tuple(mono_fonts);
    let lang_clause = if has_cjk {
        "lang: \"zh\", region: \"cn\", "
    } else {
        "lang: \"en\", "
    };
    out.push_str(&format!(
        "#set text(font: {font_list}, size: 10.5pt, fill: rgb(\"#1e293b\"), {lang_clause})\n"
    ));
    out.push_str("#set par(leading: 0.72em, spacing: 0.9em, justify: true)\n");
    out.push_str(&format!(
        "#show raw: set text(font: {mono_list}, size: 9pt)\n"
    ));
    out.push_str(
        "#show raw.where(block: true): it => block(\n  width: 100%,\n  fill: rgb(\"#f8fafc\"),\n  stroke: 0.6pt + rgb(\"#cbd5e1\"),\n  radius: 4pt,\n  inset: 9pt,\n  breakable: true,\n  it,\n)\n",
    );
    out.push_str(
        "#show raw.where(block: false): it => box(\n  fill: rgb(\"#f1f5f9\"),\n  inset: (x: 3pt, y: 0pt),\n  outset: (y: 2pt),\n  radius: 2.5pt,\n  it,\n)\n",
    );

    // Heading styles with keep-with-next (sticky: true)
    out.push_str(
        "#show heading.where(level: 1): it => block(above: 1.4em, below: 0.7em, sticky: true)[\n  #set text(size: 15pt, weight: \"bold\", fill: rgb(\"#0f172a\"))\n  #it\n  #v(-0.35em)\n  #line(length: 100%, stroke: 0.8pt + rgb(\"#e2e8f0\"))\n]\n",
    );
    out.push_str(
        "#show heading.where(level: 2): it => block(above: 1.2em, below: 0.55em, sticky: true)[\n  #set text(size: 12.8pt, weight: \"bold\", fill: rgb(\"#1e293b\"))\n  #it\n]\n",
    );
    out.push_str(
        "#show heading.where(level: 3): it => block(above: 1.0em, below: 0.45em, sticky: true)[\n  #set text(size: 11.2pt, weight: \"semibold\", fill: rgb(\"#334155\"))\n  #it\n]\n",
    );
    out.push_str(
        "#show heading.where(level: 4): it => block(above: 0.85em, below: 0.35em, sticky: true)[\n  #set text(size: 10.5pt, weight: \"semibold\", fill: rgb(\"#475569\"))\n  #it\n]\n",
    );

    // Table defaults (clean lines, generous padding, subtle header & zebra tint)
    out.push_str(
        "#set table(\n  inset: (x: 8pt, y: 6pt),\n  stroke: 0.5pt + rgb(\"#cbd5e1\"),\n  fill: (_, y) => if y == 0 { rgb(\"#f1f5f9\") } else if calc.odd(y) { white } else { rgb(\"#f8fafc\") },\n)\n",
    );
    out.push_str("#show table.cell.where(y: 0): set text(weight: \"bold\", fill: rgb(\"#0f172a\"), size: 9.5pt)\n");
    out.push_str("#show table.cell: set text(size: 9.5pt)\n");
    out.push_str("#set list(indent: 1em, body-indent: 0.5em)\n");
    out.push_str("#set enum(indent: 1em, body-indent: 0.5em)\n");

    // Title Banner
    if !title.is_empty() {
        out.push_str("#block(below: 1.1em)[\n");
        out.push_str(&format!(
            "  #text(size: 20pt, weight: \"bold\", fill: rgb(\"#0f172a\"))[{}]\n",
            escape_markup(title)
        ));
        if !subtitle.is_empty() {
            out.push_str(&format!(
                "  #v(0.25em)\n  #text(size: 11.5pt, fill: rgb(\"#475569\"))[{}]\n",
                escape_markup(subtitle)
            ));
        }
        if !author.is_empty() {
            out.push_str(&format!(
                "  #v(0.2em)\n  #text(size: 9.5pt, fill: rgb(\"#64748b\"))[{}]\n",
                escape_markup(author)
            ));
        }
        out.push_str("  #v(0.45em)\n  #line(length: 100%, stroke: 1.4pt + rgb(\"#0f172a\"))\n");
        out.push_str("]\n\n");
    }

    // Optional Table of Contents
    if req.toc.unwrap_or(false) {
        let toc_title = if has_cjk { "目录" } else { "Contents" };
        out.push_str(&format!(
            "#outline(title: \"{toc_title}\", indent: auto, depth: 3)\n#v(0.8em)\n\n"
        ));
    }

    // Render Markdown if provided
    if let Some(md) = req.markdown.as_deref() {
        if !md.trim().is_empty() {
            append_markdown(&mut out, md);
        }
    }

    // Render structured blocks (OfficePdf compatibility)
    if !req.blocks.is_empty() {
        append_blocks(&mut out, &req.blocks);
    }

    // Render structured sections
    if !req.sections.is_empty() {
        append_sections(&mut out, &req.sections);
    }

    out
}

fn append_sections(out: &mut String, sections: &[Section]) {
    for section in sections {
        let heading = section.heading.as_deref().unwrap_or("").trim();
        if !heading.is_empty() {
            let level = section.level.unwrap_or(1).clamp(1, 4);
            append_heading(out, level, heading);
        }
        if let Some(md) = section.markdown.as_deref() {
            if !md.trim().is_empty() {
                append_markdown(out, md);
            }
        }
        if let Some(body) = section.body.as_deref() {
            if !body.trim().is_empty() {
                append_markdown(out, body);
            }
        }
        if !section.blocks.is_empty() {
            append_blocks(out, &section.blocks);
        }
    }
}

fn append_blocks(out: &mut String, blocks: &[DocBlock]) {
    for block in blocks {
        let kind = block.block_type.trim().to_ascii_lowercase();
        match kind.as_str() {
            "heading" => {
                let text = block.text.as_deref().unwrap_or("").trim();
                if !text.is_empty() {
                    let level = block.level.unwrap_or(1).clamp(1, 4);
                    append_heading(out, level, text);
                }
            }
            "paragraph" => {
                let text = block.text.as_deref().unwrap_or("");
                append_paragraph(out, text);
            }
            "bullet" => {
                let text = block.text.as_deref().unwrap_or("").trim();
                if !text.is_empty() {
                    out.push_str("- ");
                    out.push_str(&format_inline(text));
                    out.push('\n');
                }
            }
            "quote" | "blockquote" => {
                let text = block.text.as_deref().unwrap_or("").trim();
                if !text.is_empty() {
                    append_blockquote(out, text);
                }
            }
            "code" => {
                let code = block.text.as_deref().unwrap_or("");
                let lang = block.language.as_deref().unwrap_or("");
                append_code_block(out, code, lang);
            }
            "table" => {
                if !block.rows.is_empty() {
                    append_table(out, &block.rows);
                }
            }
            "page_break" | "pagebreak" => {
                out.push_str("\n#pagebreak(weak: true)\n\n");
            }
            _ => {
                let text = block.text.as_deref().unwrap_or("");
                if !text.trim().is_empty() {
                    append_paragraph(out, text);
                }
            }
        }
    }
}

fn append_heading(out: &mut String, level: u8, text: &str) {
    out.push('\n');
    for _ in 0..level.clamp(1, 4) {
        out.push('=');
    }
    out.push(' ');
    out.push_str(&format_inline(text));
    out.push_str("\n\n");
}

fn append_paragraph(out: &mut String, text: &str) {
    let trimmed = text.trim();
    if trimmed.is_empty() {
        return;
    }
    let lines: Vec<&str> = trimmed.lines().collect();
    for (idx, line) in lines.iter().enumerate() {
        if idx > 0 {
            out.push_str(" \\\n");
        }
        out.push_str(&format_inline(line));
    }
    out.push_str("\n\n");
}

fn append_blockquote(out: &mut String, text: &str) {
    out.push_str(
        "#block(inset: (left: 10pt, y: 4pt), stroke: (left: 2.5pt + rgb(\"#94a3b8\")), fill: rgb(\"#f8fafc\"), width: 100%)[\n",
    );
    out.push_str("  #set text(fill: rgb(\"#475569\"))\n  ");
    out.push_str(&format_inline(text));
    out.push_str("\n]\n\n");
}

fn append_code_block(out: &mut String, code: &str, lang: &str) {
    let clean_lang: String = lang
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '_' | '+' | '#'))
        .take(24)
        .collect();
    let max_backticks = longest_backtick_run(code);
    let fence_len = (max_backticks + 1).max(3);
    let fence: String = "`".repeat(fence_len);
    out.push('\n');
    out.push_str(&fence);
    if !clean_lang.is_empty() {
        out.push_str(&clean_lang);
    }
    out.push('\n');
    out.push_str(code);
    if !code.ends_with('\n') {
        out.push('\n');
    }
    out.push_str(&fence);
    out.push_str("\n\n");
}

fn append_table(out: &mut String, rows: &[Vec<String>]) {
    if rows.is_empty() {
        return;
    }
    let cols = rows.iter().map(Vec::len).max().unwrap_or(0).clamp(1, 32);
    out.push_str(&format!("\n#table(\n  columns: {cols},\n"));
    for (r_idx, row) in rows.iter().enumerate() {
        if r_idx == 0 {
            out.push_str("  table.header(\n");
            for c_idx in 0..cols {
                let val = row.get(c_idx).map(String::as_str).unwrap_or("");
                out.push_str("    [");
                out.push_str(&format_inline(val.trim()));
                out.push_str("],\n");
            }
            out.push_str("  ),\n");
        } else {
            for c_idx in 0..cols {
                let val = row.get(c_idx).map(String::as_str).unwrap_or("");
                out.push_str("  [");
                out.push_str(&format_inline(val.trim()));
                out.push_str("],\n");
            }
        }
    }
    out.push_str(")\n\n");
}

/// Clean Markdown-to-Typst converter supporting headings, lists, fenced code blocks,
/// GFM pipe tables with repeating headers, blockquotes, horizontal rules, page breaks, and inline markup.
fn append_markdown(out: &mut String, md: &str) {
    let normalized = md.replace("\r\n", "\n");
    let lines: Vec<&str> = normalized.lines().collect();
    let mut i = 0;

    while i < lines.len() {
        let line = lines[i];
        let trimmed = line.trim();

        if trimmed.is_empty() {
            i += 1;
            continue;
        }

        // Explicit page break markers
        if matches!(
            trimmed,
            "<!-- pagebreak -->" | "<!-- page_break -->" | "\\pagebreak" | "\\newpage"
        ) {
            out.push_str("\n#pagebreak(weak: true)\n\n");
            i += 1;
            continue;
        }

        // Horizontal rule
        if is_horizontal_rule(trimmed) {
            out.push_str("\n#line(length: 100%, stroke: 0.6pt + rgb(\"#cbd5e1\"))\n\n");
            i += 1;
            continue;
        }

        // Fenced code block (``` or ~~~)
        if let Some((fence_char, fence_len, lang)) = parse_code_fence_open(trimmed) {
            i += 1;
            let mut code = String::new();
            while i < lines.len() {
                let cur = lines[i].trim();
                if is_code_fence_close(cur, fence_char, fence_len) {
                    i += 1;
                    break;
                }
                code.push_str(lines[i]);
                code.push('\n');
                i += 1;
            }
            append_code_block(out, &code, lang);
            continue;
        }

        // ATX Heading (# .. ####)
        if let Some((level, heading_text)) = parse_atx_heading(trimmed) {
            append_heading(out, level, heading_text);
            i += 1;
            continue;
        }

        // GFM Pipe Table (header row + separator row)
        if i + 1 < lines.len()
            && line.contains('|')
            && is_markdown_table_separator(lines[i + 1].trim())
        {
            let mut rows = Vec::new();
            rows.push(parse_table_row(line));
            i += 2; // skip header + separator
            while i < lines.len() {
                let row_line = lines[i].trim();
                if row_line.is_empty() || !row_line.contains('|') {
                    break;
                }
                rows.push(parse_table_row(row_line));
                i += 1;
            }
            append_table(out, &rows);
            continue;
        }

        // Blockquote (> ...)
        if trimmed.starts_with('>') {
            let mut quote_lines = Vec::new();
            while i < lines.len() {
                let cur = lines[i].trim();
                if let Some(rest) = cur.strip_prefix('>') {
                    quote_lines.push(rest.trim());
                    i += 1;
                } else {
                    break;
                }
            }
            append_blockquote(out, &quote_lines.join(" "));
            continue;
        }

        // Unordered list (- , * , + )
        if let Some(item_text) = parse_unordered_item(trimmed) {
            out.push_str("- ");
            out.push_str(&format_inline(item_text));
            out.push('\n');
            i += 1;
            continue;
        }

        // Ordered list (1. , 2. )
        if let Some(item_text) = parse_ordered_item(trimmed) {
            out.push_str("+ ");
            out.push_str(&format_inline(item_text));
            out.push('\n');
            i += 1;
            continue;
        }

        // Regular paragraph (consume contiguous non-block lines)
        let mut para = Vec::new();
        while i < lines.len() {
            let cur = lines[i].trim();
            if cur.is_empty()
                || parse_code_fence_open(cur).is_some()
                || parse_atx_heading(cur).is_some()
                || is_horizontal_rule(cur)
                || cur.starts_with('>')
                || parse_unordered_item(cur).is_some()
                || parse_ordered_item(cur).is_some()
                || (i + 1 < lines.len()
                    && cur.contains('|')
                    && is_markdown_table_separator(lines[i + 1].trim()))
            {
                break;
            }
            para.push(cur);
            i += 1;
        }
        if !para.is_empty() {
            append_paragraph(out, &para.join("\n"));
        }
    }
}

fn parse_atx_heading(trimmed: &str) -> Option<(u8, &str)> {
    let hashes = trimmed.bytes().take_while(|&b| b == b'#').count();
    if hashes == 0 || hashes > 6 {
        return None;
    }
    let rest = &trimmed[hashes..];
    if !rest.starts_with(' ') && !rest.starts_with('\t') {
        return None;
    }
    let text = rest.trim().trim_end_matches('#').trim();
    if text.is_empty() {
        return None;
    }
    Some(((hashes as u8).clamp(1, 4), text))
}

fn parse_code_fence_open(trimmed: &str) -> Option<(char, usize, &str)> {
    let first = trimmed.chars().next()?;
    if first != '`' && first != '~' {
        return None;
    }
    let count = trimmed.chars().take_while(|&c| c == first).count();
    if count < 3 {
        return None;
    }
    let lang = trimmed[count..].trim();
    Some((first, count, lang))
}

fn is_code_fence_close(trimmed: &str, fence_char: char, min_len: usize) -> bool {
    let count = trimmed.chars().take_while(|&c| c == fence_char).count();
    count >= min_len && trimmed[count..].trim().is_empty()
}

fn is_horizontal_rule(trimmed: &str) -> bool {
    let chars: Vec<char> = trimmed.chars().filter(|c| !c.is_whitespace()).collect();
    chars.len() >= 3
        && (chars.iter().all(|&c| c == '-')
            || chars.iter().all(|&c| c == '*')
            || chars.iter().all(|&c| c == '_'))
}

fn is_markdown_table_separator(trimmed: &str) -> bool {
    if !trimmed.contains('-') || !trimmed.contains('|') {
        return false;
    }
    let stripped = trimmed.trim_matches('|');
    if stripped.is_empty() {
        return false;
    }
    stripped.split('|').all(|cell| {
        let c = cell.trim();
        !c.is_empty() && c.chars().all(|ch| matches!(ch, '-' | ':'))
    })
}

fn parse_table_row(line: &str) -> Vec<String> {
    let stripped = line.trim().trim_start_matches('|').trim_end_matches('|');
    stripped
        .split('|')
        .map(|cell| cell.trim().to_string())
        .collect()
}

fn parse_unordered_item(trimmed: &str) -> Option<&str> {
    for prefix in ["- ", "* ", "+ "] {
        if let Some(rest) = trimmed.strip_prefix(prefix) {
            return Some(rest.trim());
        }
    }
    None
}

fn parse_ordered_item(trimmed: &str) -> Option<&str> {
    let digits = trimmed.bytes().take_while(|b| b.is_ascii_digit()).count();
    if digits == 0 || digits > 4 {
        return None;
    }
    let rest = &trimmed[digits..];
    rest.strip_prefix(". ").map(str::trim)
}

/// Safely translates inline Markdown (`code`, **bold**, *italic*, [label](url)) into Typst markup.
fn format_inline(input: &str) -> String {
    let chars: Vec<char> = input.chars().collect();
    let len = chars.len();
    let mut out = String::with_capacity(input.len() + 16);
    let mut i = 0;

    while i < len {
        // Inline code: `...`
        if chars[i] == '`' {
            if let Some(end) = find_char(&chars, i + 1, '`') {
                let code: String = chars[i + 1..end].iter().collect();
                out.push_str("#raw(");
                push_typst_string(&mut out, &code);
                out.push(')');
                i = end + 1;
                continue;
            }
        }

        // Bold: **...**
        if i + 1 < len && chars[i] == '*' && chars[i + 1] == '*' {
            if let Some(end) = find_double(&chars, i + 2, '*') {
                let inner: String = chars[i + 2..end].iter().collect();
                out.push_str("#strong[");
                out.push_str(&escape_markup(&inner));
                out.push(']');
                i = end + 2;
                continue;
            }
        }

        // Italic: *...*
        if chars[i] == '*' && (i + 1 < len && chars[i + 1] != '*') {
            if let Some(end) = find_char(&chars, i + 1, '*') {
                if end > i + 1 {
                    let inner: String = chars[i + 1..end].iter().collect();
                    out.push_str("#emph[");
                    out.push_str(&escape_markup(&inner));
                    out.push(']');
                    i = end + 1;
                    continue;
                }
            }
        }

        // Markdown link: [text](https://...)
        if chars[i] == '[' {
            if let Some(close_bracket) = find_char(&chars, i + 1, ']') {
                if close_bracket + 1 < len && chars[close_bracket + 1] == '(' {
                    if let Some(close_paren) = find_char(&chars, close_bracket + 2, ')') {
                        let label: String = chars[i + 1..close_bracket].iter().collect();
                        let url: String = chars[close_bracket + 2..close_paren].iter().collect();
                        let trimmed_url = url.trim();
                        if trimmed_url.starts_with("http://") || trimmed_url.starts_with("https://")
                        {
                            out.push_str("#link(");
                            push_typst_string(&mut out, trimmed_url);
                            out.push_str(")[");
                            out.push_str(&escape_markup(&label));
                            out.push(']');
                            i = close_paren + 1;
                            continue;
                        }
                    }
                }
            }
        }

        push_escaped_char(&mut out, chars[i]);
        i += 1;
    }

    out
}

fn find_char(chars: &[char], start: usize, needle: char) -> Option<usize> {
    (start..chars.len()).find(|&idx| chars[idx] == needle)
}

fn find_double(chars: &[char], start: usize, needle: char) -> Option<usize> {
    (start..chars.len().saturating_sub(1))
        .find(|&idx| chars[idx] == needle && chars[idx + 1] == needle)
}

pub fn escape_markup(text: &str) -> String {
    let mut out = String::with_capacity(text.len() + 8);
    for ch in text.chars() {
        push_escaped_char(&mut out, ch);
    }
    out
}

fn push_escaped_char(out: &mut String, ch: char) {
    if matches!(
        ch,
        '\\' | '#' | '*' | '_' | '`' | '$' | '<' | '>' | '@' | '[' | ']' | '~' | '=' | '+' | '-' | '/'
    ) {
        out.push('\\');
    }
    out.push(ch);
}

fn push_typst_string(out: &mut String, s: &str) {
    out.push('"');
    for ch in s.chars() {
        match ch {
            '\\' => out.push_str("\\\\"),
            '"' => out.push_str("\\\""),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c => out.push(c),
        }
    }
    out.push('"');
}

fn format_font_tuple(fonts: &[String]) -> String {
    let mut s = String::from("(");
    for fam in fonts {
        push_typst_string(&mut s, fam);
        s.push_str(", ");
    }
    s.push(')');
    s
}

fn longest_backtick_run(text: &str) -> usize {
    let mut best = 0;
    let mut cur = 0;
    for ch in text.chars() {
        if ch == '`' {
            cur += 1;
            if cur > best {
                best = cur;
            }
        } else {
            cur = 0;
        }
    }
    best
}
