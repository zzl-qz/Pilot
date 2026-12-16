use scraper::{ElementRef, Html, Node, Selector};
use url::Url;

use crate::ExtractMarkdownResponse;

pub const DEFAULT_MAX_CHARS: usize = 50_000;
pub const HARD_MAX_CHARS: usize = 200_000;

const BLOCKED_TAGS: &[&str] = &[
    "script", "style", "noscript", "template", "svg", "iframe", "canvas", "nav", "footer",
    "aside", "form", "button", "input", "select", "textarea", "dialog", "menu",
];

const NOISE_KEYWORDS: &[&str] = &[
    "cookie",
    "consent",
    "banner",
    "sidebar",
    "navbar",
    "nav-bar",
    "footer",
    "advert",
    "ad-slot",
    "ad-container",
    "sponsored",
    "promo",
    "popup",
    "modal",
    "social-share",
    "share-bar",
    "breadcrumb",
    "comment-form",
];

/// Performs lightweight Readability-style main-content detection and converts HTML to clean Markdown.
pub fn html_to_markdown(html: &str, base_url: Option<&str>, max_chars: usize) -> ExtractMarkdownResponse {
    let limit = max_chars.clamp(256, HARD_MAX_CHARS);
    let doc = Html::parse_document(html);
    let base = base_url.and_then(|u| Url::parse(u.trim()).ok());

    let title = extract_title(&doc);
    let root = pick_content_root(&doc);

    let mut raw_md = String::with_capacity(html.len().min(32 * 1024));
    if let Some(el) = root {
        render_element(el, base.as_ref(), &mut raw_md, 0);
    }

    let cleaned = normalize_markdown(&raw_md);
    let total_chars = cleaned.chars().count();
    let (markdown, truncated) = if total_chars > limit {
        let mut cut: String = cleaned.chars().take(limit).collect();
        cut.push_str("\n\n…[truncated]");
        (cut, true)
    } else {
        (cleaned, false)
    };

    ExtractMarkdownResponse {
        title,
        text_length: markdown.chars().count(),
        markdown,
        truncated,
    }
}

fn extract_title(doc: &Html) -> String {
    if let Ok(sel) = Selector::parse("title") {
        if let Some(el) = doc.select(&sel).next() {
            let text = collapse_whitespace(&el.text().collect::<String>());
            if !text.is_empty() {
                return text;
            }
        }
    }
    if let Ok(sel) = Selector::parse("h1") {
        if let Some(el) = doc.select(&sel).next() {
            let text = collapse_whitespace(&el.text().collect::<String>());
            if !text.is_empty() {
                return text;
            }
        }
    }
    String::new()
}

fn pick_content_root(doc: &Html) -> Option<ElementRef<'_>> {
    // 1. Prefer semantic main/article containers if they carry substantial text.
    for selector_str in ["article", "main", "[role='main']"] {
        if let Ok(sel) = Selector::parse(selector_str) {
            let mut best: Option<(ElementRef<'_>, f64)> = None;
            for el in doc.select(&sel) {
                if is_noise_element(el) {
                    continue;
                }
                let score = score_container(el);
                if score > 80.0 && best.as_ref().is_none_or(|(_, s)| score > *s) {
                    best = Some((el, score));
                }
            }
            if let Some((el, _)) = best {
                return Some(el);
            }
        }
    }

    // 2. Score div/section candidates by non-link text density.
    if let Ok(sel) = Selector::parse("div, section") {
        let mut best: Option<(ElementRef<'_>, f64)> = None;
        for el in doc.select(&sel) {
            if is_noise_element(el) {
                continue;
            }
            let score = score_container(el);
            if score > 160.0 && best.as_ref().is_none_or(|(_, s)| score > *s) {
                best = Some((el, score));
            }
        }
        if let Some((el, _)) = best {
            return Some(el);
        }
    }

    // 3. Fallback to <body> or document root.
    Selector::parse("body")
        .ok()
        .and_then(|sel| doc.select(&sel).next())
        .or_else(|| Some(doc.root_element()))
}

fn score_container(el: ElementRef<'_>) -> f64 {
    let mut text_chars = 0usize;
    let mut link_chars = 0usize;
    let mut para_count = 0usize;

    for desc in el.descendants() {
        if let Some(child_el) = ElementRef::wrap(desc) {
            let tag = child_el.value().name();
            if tag == "p" {
                para_count += 1;
            }
        }
        if let Node::Text(t) = desc.value() {
            let mut in_blocked = false;
            let mut in_link = false;
            for anc in desc.ancestors() {
                if anc == *el {
                    break;
                }
                if let Some(anc_el) = ElementRef::wrap(anc) {
                    let tag = anc_el.value().name();
                    if BLOCKED_TAGS.contains(&tag) || is_noise_element(anc_el) {
                        in_blocked = true;
                        break;
                    }
                    if tag == "a" {
                        in_link = true;
                    }
                }
            }
            if in_blocked {
                continue;
            }
            let len = t.trim().chars().count();
            text_chars += len;
            if in_link {
                link_chars += len;
            }
        }
    }

    if text_chars == 0 {
        return 0.0;
    }
    let link_ratio = link_chars as f64 / text_chars as f64;
    if link_ratio > 0.65 {
        return 0.0;
    }
    (text_chars as f64) * (1.0 - link_ratio * 0.7) + (para_count as f64 * 25.0)
}

fn is_noise_element(el: ElementRef<'_>) -> bool {
    let val = el.value();
    if BLOCKED_TAGS.contains(&val.name()) {
        return true;
    }
    if val.attr("aria-hidden").is_some_and(|v| v.eq_ignore_ascii_case("true"))
        || val.attr("hidden").is_some()
    {
        return true;
    }
    if let Some(style) = val.attr("style") {
        let compact: String = style
            .chars()
            .filter(|c| !c.is_whitespace())
            .collect::<String>()
            .to_ascii_lowercase();
        if compact.contains("display:none") || compact.contains("visibility:hidden") {
            return true;
        }
    }
    for attr in ["class", "id", "role"] {
        if let Some(raw) = val.attr(attr) {
            let lower = raw.to_ascii_lowercase();
            if attr == "role" && matches!(lower.as_str(), "navigation" | "banner" | "complementary" | "contentinfo") {
                return true;
            }
            for kw in NOISE_KEYWORDS {
                if lower.contains(kw) {
                    return true;
                }
            }
        }
    }
    false
}

fn render_element(el: ElementRef<'_>, base: Option<&Url>, out: &mut String, depth: usize) {
    if depth > 64 || is_noise_element(el) {
        return;
    }
    let tag = el.value().name();

    match tag {
        "h1" | "h2" | "h3" | "h4" | "h5" | "h6" => {
            let level = tag[1..].parse::<usize>().unwrap_or(2).clamp(1, 6);
            let text = collapse_whitespace(&collect_inline(el, base, depth + 1));
            if !text.is_empty() {
                out.push_str("\n\n");
                for _ in 0..level {
                    out.push('#');
                }
                out.push(' ');
                out.push_str(&text);
                out.push_str("\n\n");
            }
        }
        "p" => {
            let text = collapse_whitespace(&collect_inline(el, base, depth + 1));
            if !text.is_empty() {
                out.push_str("\n\n");
                out.push_str(&text);
                out.push_str("\n\n");
            }
        }
        "pre" => {
            let code = el.text().collect::<String>();
            let trimmed = code.trim_matches('\n');
            if !trimmed.is_empty() {
                out.push_str("\n\n```\n");
                out.push_str(trimmed);
                out.push_str("\n```\n\n");
            }
        }
        "blockquote" => {
            let text = collapse_whitespace(&collect_inline(el, base, depth + 1));
            if !text.is_empty() {
                out.push_str("\n\n> ");
                out.push_str(&text);
                out.push_str("\n\n");
            }
        }
        "ul" | "ol" => {
            let ordered = tag == "ol";
            out.push('\n');
            let mut idx = 1usize;
            for child in el.children() {
                if let Some(child_el) = ElementRef::wrap(child) {
                    if child_el.value().name() == "li" && !is_noise_element(child_el) {
                        let item = collapse_whitespace(&collect_inline(child_el, base, depth + 1));
                        if !item.is_empty() {
                            if ordered {
                                out.push_str(&format!("{idx}. {item}\n"));
                                idx += 1;
                            } else {
                                out.push_str(&format!("- {item}\n"));
                            }
                        }
                    }
                }
            }
            out.push('\n');
        }
        "table" => {
            render_table(el, base, out, depth + 1);
        }
        "hr" => {
            out.push_str("\n\n---\n\n");
        }
        "br" => {
            out.push('\n');
        }
        _ => {
            for child in el.children() {
                match child.value() {
                    Node::Element(_) => {
                        if let Some(child_el) = ElementRef::wrap(child) {
                            render_element(child_el, base, out, depth + 1);
                        }
                    }
                    Node::Text(t) => {
                        let s = collapse_whitespace(t);
                        if !s.is_empty() {
                            if !out.is_empty() && !out.ends_with(['\n', ' ']) {
                                out.push(' ');
                            }
                            out.push_str(&s);
                        }
                    }
                    _ => {}
                }
            }
        }
    }
}

fn collect_inline(el: ElementRef<'_>, base: Option<&Url>, depth: usize) -> String {
    if depth > 64 || is_noise_element(el) {
        return String::new();
    }
    let mut out = String::new();
    for child in el.children() {
        match child.value() {
            Node::Text(t) => out.push_str(t),
            Node::Element(_) => {
                if let Some(child_el) = ElementRef::wrap(child) {
                    if is_noise_element(child_el) {
                        continue;
                    }
                    match child_el.value().name() {
                        "a" => {
                            let label = collapse_whitespace(&collect_inline(child_el, base, depth + 1));
                            let href = child_el.value().attr("href").unwrap_or("").trim();
                            if label.is_empty() {
                                continue;
                            }
                            if let Some(resolved) = resolve_http_href(href, base) {
                                out.push_str(&format!("[{label}]({resolved})"));
                            } else {
                                out.push_str(&label);
                            }
                        }
                        "code" => {
                            let code = collapse_whitespace(&child_el.text().collect::<String>());
                            if !code.is_empty() {
                                out.push('`');
                                out.push_str(&code.replace('`', "'"));
                                out.push('`');
                            }
                        }
                        "strong" | "b" => {
                            let inner = collapse_whitespace(&collect_inline(child_el, base, depth + 1));
                            if !inner.is_empty() {
                                out.push_str(&format!("**{inner}**"));
                            }
                        }
                        "em" | "i" => {
                            let inner = collapse_whitespace(&collect_inline(child_el, base, depth + 1));
                            if !inner.is_empty() {
                                out.push_str(&format!("*{inner}*"));
                            }
                        }
                        "br" => out.push(' '),
                        _ => out.push_str(&collect_inline(child_el, base, depth + 1)),
                    }
                }
            }
            _ => {}
        }
    }
    out
}

fn render_table(table: ElementRef<'_>, base: Option<&Url>, out: &mut String, depth: usize) {
    let Ok(tr_sel) = Selector::parse("tr") else {
        return;
    };
    let Ok(cell_sel) = Selector::parse("th, td") else {
        return;
    };
    let mut rows: Vec<Vec<String>> = Vec::new();
    for tr in table.select(&tr_sel) {
        let mut cells = Vec::new();
        for cell in tr.select(&cell_sel) {
            let text = collapse_whitespace(&collect_inline(cell, base, depth + 1))
                .replace('|', "\\|");
            cells.push(text);
        }
        if !cells.is_empty() {
            rows.push(cells);
        }
        if rows.len() >= 100 {
            break;
        }
    }
    if rows.is_empty() {
        return;
    }
    let cols = rows.iter().map(Vec::len).max().unwrap_or(1).min(16);
    out.push_str("\n\n");
    for (r_idx, row) in rows.iter().enumerate() {
        out.push('|');
        for c in 0..cols {
            let val = row.get(c).map(String::as_str).unwrap_or("");
            out.push(' ');
            out.push_str(val);
            out.push_str(" |");
        }
        out.push('\n');
        if r_idx == 0 {
            out.push('|');
            for _ in 0..cols {
                out.push_str(" --- |");
            }
            out.push('\n');
        }
    }
    out.push('\n');
}

fn resolve_http_href(href: &str, base: Option<&Url>) -> Option<String> {
    if href.is_empty() || href.starts_with('#') || href.starts_with("javascript:") || href.starts_with("mailto:") {
        return None;
    }
    let url = if let Some(base_url) = base {
        base_url.join(href).ok()?
    } else {
        Url::parse(href).ok()?
    };
    if matches!(url.scheme(), "http" | "https") {
        Some(url.to_string())
    } else {
        None
    }
}

pub fn collapse_whitespace(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut prev_space = true;
    for ch in text.chars() {
        if ch.is_whitespace() {
            if !prev_space {
                out.push(' ');
                prev_space = true;
            }
        } else {
            out.push(ch);
            prev_space = false;
        }
    }
    if out.ends_with(' ') {
        out.pop();
    }
    out
}

fn normalize_markdown(raw: &str) -> String {
    let mut lines = Vec::new();
    let mut blank_streak = 0usize;
    let mut in_code = false;
    for line in raw.replace("\r\n", "\n").lines() {
        let trimmed = line.trim_end();
        if trimmed.trim_start().starts_with("```") {
            in_code = !in_code;
            blank_streak = 0;
            lines.push(trimmed.to_string());
            continue;
        }
        if in_code {
            lines.push(trimmed.to_string());
            continue;
        }
        let clean = trimmed.trim();
        if clean.is_empty() {
            blank_streak += 1;
            if blank_streak <= 1 && !lines.is_empty() {
                lines.push(String::new());
            }
        } else {
            blank_streak = 0;
            lines.push(clean.to_string());
        }
    }
    while lines.last().is_some_and(String::is_empty) {
        lines.pop();
    }
    lines.join("\n")
}
