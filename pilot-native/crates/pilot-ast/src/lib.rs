use serde::{Deserialize, Serialize};
use std::collections::BTreeSet;
use tree_sitter::{Language, Node, Parser};

const MAX_SIGNATURE_CHARS: usize = 140;
const MAX_AST_DEPTH: usize = 256;
const MAX_SOURCE_BYTES: usize = 8 * 1024 * 1024;
const MAX_SYMBOLS: usize = 20_000;
const MAX_IDENTIFIERS: usize = 50_000;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ExtractedSymbol {
    pub name: String,
    pub kind: String,
    pub start_line: usize,
    pub end_line: usize,
    pub signature: String,
    pub container_name: String,
    pub nested: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AstExtractRequest {
    pub ext: String,
    pub content: String,
    #[serde(default)]
    pub include_identifiers: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AstExtractResponse {
    pub supported: bool,
    pub language: String,
    pub symbols: Vec<ExtractedSymbol>,
    #[serde(default)]
    pub identifiers: Vec<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum LangKind {
    Java,
    TypeScript,
    Tsx,
    JavaScript,
    Python,
    Go,
    Rust,
    C,
    Cpp,
    CSharp,
    Css,
    Json,
}

impl LangKind {
    fn from_ext(ext: &str) -> Option<Self> {
        match ext.trim().trim_start_matches('.').to_ascii_lowercase().as_str() {
            "java" => Some(Self::Java),
            "ts" | "mts" | "cts" => Some(Self::TypeScript),
            "tsx" => Some(Self::Tsx),
            "js" | "jsx" | "mjs" | "cjs" => Some(Self::JavaScript),
            "py" | "pyi" => Some(Self::Python),
            "go" => Some(Self::Go),
            "rs" => Some(Self::Rust),
            "c" | "h" => Some(Self::C),
            "cc" | "cpp" | "cxx" | "hpp" | "hh" => Some(Self::Cpp),
            "cs" => Some(Self::CSharp),
            "css" | "scss" | "less" => Some(Self::Css),
            "json" | "jsonc" => Some(Self::Json),
            _ => None,
        }
    }

    fn name(self) -> &'static str {
        match self {
            Self::Java => "java",
            Self::TypeScript | Self::Tsx => "typescript",
            Self::JavaScript => "javascript",
            Self::Python => "python",
            Self::Go => "go",
            Self::Rust => "rust",
            Self::C => "c",
            Self::Cpp => "cpp",
            Self::CSharp => "csharp",
            Self::Css => "css",
            Self::Json => "json",
        }
    }

    fn ts_language(self) -> Language {
        match self {
            Self::Java => tree_sitter_java::LANGUAGE.into(),
            Self::TypeScript => tree_sitter_typescript::LANGUAGE_TYPESCRIPT.into(),
            Self::Tsx => tree_sitter_typescript::LANGUAGE_TSX.into(),
            Self::JavaScript => tree_sitter_javascript::LANGUAGE.into(),
            Self::Python => tree_sitter_python::LANGUAGE.into(),
            Self::Go => tree_sitter_go::LANGUAGE.into(),
            Self::Rust => tree_sitter_rust::LANGUAGE.into(),
            Self::C => tree_sitter_c::LANGUAGE.into(),
            Self::Cpp => tree_sitter_cpp::LANGUAGE.into(),
            Self::CSharp => tree_sitter_c_sharp::LANGUAGE.into(),
            Self::Css => tree_sitter_css::LANGUAGE.into(),
            Self::Json => tree_sitter_json::LANGUAGE.into(),
        }
    }
}

pub fn supports_extension(ext: &str) -> bool {
    LangKind::from_ext(ext).is_some()
}

pub fn extract(req: &AstExtractRequest) -> AstExtractResponse {
    let Some(lang) = LangKind::from_ext(&req.ext) else {
        return AstExtractResponse {
            supported: false,
            language: "text".to_string(),
            symbols: Vec::new(),
            identifiers: Vec::new(),
        };
    };

    if req.content.len() > MAX_SOURCE_BYTES {
        return AstExtractResponse {
            supported: true,
            language: lang.name().to_string(),
            symbols: Vec::new(),
            identifiers: Vec::new(),
        };
    }

    let mut parser = Parser::new();
    if parser.set_language(&lang.ts_language()).is_err() {
        return AstExtractResponse {
            supported: false,
            language: lang.name().to_string(),
            symbols: Vec::new(),
            identifiers: Vec::new(),
        };
    }

    let Some(tree) = parser.parse(&req.content, None) else {
        return AstExtractResponse {
            supported: true,
            language: lang.name().to_string(),
            symbols: Vec::new(),
            identifiers: Vec::new(),
        };
    };

    let lines: Vec<&str> = req.content.lines().collect();
    let src = req.content.as_bytes();
    let mut symbols = Vec::new();
    let mut containers: Vec<String> = Vec::new();

    collect_symbols(lang, tree.root_node(), src, &lines, &mut containers, &mut symbols, 0);

    let identifiers = if req.include_identifiers {
        let mut set = BTreeSet::new();
        collect_identifiers(tree.root_node(), src, &mut set, 0);
        set.into_iter().collect()
    } else {
        Vec::new()
    };

    AstExtractResponse {
        supported: true,
        language: lang.name().to_string(),
        symbols,
        identifiers,
    }
}

fn node_text<'a>(node: Node<'_>, src: &'a [u8]) -> &'a str {
    node.utf8_text(src).unwrap_or("")
}

fn line_at(lines: &[&str], one_based: usize) -> String {
    if one_based == 0 || one_based > lines.len() {
        return String::new();
    }
    truncate_sig(lines[one_based - 1].trim())
}

fn truncate_sig(raw: &str) -> String {
    let compact: String = raw.split_whitespace().collect::<Vec<_>>().join(" ");
    let mut out = String::new();
    for (idx, ch) in compact.chars().enumerate() {
        if idx >= MAX_SIGNATURE_CHARS {
            out.push('…');
            break;
        }
        out.push(ch);
    }
    out
}

fn current_container(containers: &[String]) -> String {
    containers.last().cloned().unwrap_or_default()
}

fn first_non_annotation_line(node: Node<'_>) -> usize {
    let mut cursor = node.walk();
    for child in node.children(&mut cursor) {
        let k = child.kind();
        if k == "modifiers" {
            let mut mcur = child.walk();
            for mchild in child.children(&mut mcur) {
                let mk = mchild.kind();
                if mk != "marker_annotation" && mk != "annotation" {
                    return mchild.start_position().row + 1;
                }
            }
            continue;
        }
        if k == "marker_annotation"
            || k == "annotation"
            || k == "attribute_item"
            || k == "decorator"
            || k == "attribute_list"
        {
            continue;
        }
        return child.start_position().row + 1;
    }
    node.start_position().row + 1
}

fn has_java_test_annotation(node: Node<'_>, src: &[u8]) -> bool {
    let mut cursor = node.walk();
    for child in node.children(&mut cursor) {
        if child.kind() != "modifiers" {
            continue;
        }
        let mut mcur = child.walk();
        for mchild in child.children(&mut mcur) {
            if mchild.kind() != "marker_annotation" && mchild.kind() != "annotation" {
                continue;
            }
            if let Some(name_node) = mchild.child_by_field_name("name") {
                let raw = node_text(name_node, src).trim();
                let leaf = raw.rsplit('.').next().unwrap_or(raw);
                if matches!(
                    leaf,
                    "Test" | "ParameterizedTest" | "RepeatedTest" | "TestFactory" | "TestTemplate"
                ) {
                    return true;
                }
            }
        }
    }
    false
}

fn has_java_static_final_modifiers(node: Node<'_>, src: &[u8]) -> bool {
    let mut has_static = false;
    let mut has_final = false;
    let mut cursor = node.walk();
    for child in node.children(&mut cursor) {
        if child.kind() != "modifiers" {
            continue;
        }
        let mut mcur = child.walk();
        for mchild in child.children(&mut mcur) {
            if mchild.kind() == "marker_annotation" || mchild.kind() == "annotation" {
                continue;
            }
            match node_text(mchild, src).trim() {
                "static" => has_static = true,
                "final" => has_final = true,
                _ => {}
            }
        }
    }
    has_static && has_final
}

fn has_rust_test_attribute(node: Node<'_>, src: &[u8]) -> bool {
    let mut prev = node.prev_sibling();
    while let Some(sib) = prev {
        if sib.kind() == "attribute_item" {
            let text = node_text(sib, src);
            if text.contains("test]") || text.contains("::test") {
                return true;
            }
            prev = sib.prev_sibling();
        } else {
            break;
        }
    }
    false
}

fn collect_symbols(
    lang: LangKind,
    node: Node<'_>,
    src: &[u8],
    lines: &[&str],
    containers: &mut Vec<String>,
    out: &mut Vec<ExtractedSymbol>,
    depth: usize,
) {
    if depth >= MAX_AST_DEPTH {
        return;
    }
    match lang {
        LangKind::Java => collect_java(node, src, lines, containers, out, depth),
        LangKind::TypeScript | LangKind::Tsx | LangKind::JavaScript => {
            collect_ts_js(node, src, lines, containers, out, depth)
        }
        LangKind::Python => collect_python(node, src, lines, containers, out, depth),
        LangKind::Go => collect_go(node, src, lines, out, depth),
        LangKind::Rust => collect_rust(node, src, lines, containers, out, depth),
        LangKind::C | LangKind::Cpp => collect_c_cpp(node, src, lines, containers, out, depth),
        LangKind::CSharp => collect_csharp(node, src, lines, containers, out, depth),
        LangKind::Css => collect_css(node, src, lines, out, depth),
        LangKind::Json => collect_json(node, src, lines, containers, out, depth),
    }
}

#[allow(clippy::too_many_arguments)]
fn push_symbol(
    out: &mut Vec<ExtractedSymbol>,
    name: String,
    kind: &str,
    start_line: usize,
    end_line: usize,
    signature: String,
    container_name: String,
    nested: bool,
) {
    if out.len() >= MAX_SYMBOLS {
        return;
    }
    let trimmed = name.trim().to_string();
    if trimmed.is_empty() {
        return;
    }
    let end = end_line.max(start_line);
    out.push(ExtractedSymbol {
        name: trimmed,
        kind: kind.to_string(),
        start_line,
        end_line: end,
        signature,
        container_name,
        nested,
    });
}

fn collect_java(
    node: Node<'_>,
    src: &[u8],
    lines: &[&str],
    containers: &mut Vec<String>,
    out: &mut Vec<ExtractedSymbol>,
    depth: usize,
) {
    if depth >= MAX_AST_DEPTH {
        return;
    }
    let kind = node.kind();
    let mut pushed_container = false;

    match kind {
        "class_declaration"
        | "interface_declaration"
        | "record_declaration"
        | "enum_declaration"
        | "annotation_type_declaration" => {
            if let Some(name_node) = node.child_by_field_name("name") {
                let name = node_text(name_node, src).to_string();
                let sym_kind = match kind {
                    "interface_declaration" | "annotation_type_declaration" => "INTERFACE",
                    "record_declaration" => "RECORD",
                    "enum_declaration" => "ENUM",
                    _ => "CLASS",
                };
                let start = first_non_annotation_line(node);
                let end = node.end_position().row + 1;
                let container = current_container(containers);
                push_symbol(
                    out,
                    name.clone(),
                    sym_kind,
                    start,
                    end,
                    line_at(lines, start),
                    container.clone(),
                    !container.is_empty(),
                );
                containers.push(name);
                pushed_container = true;
            }
        }
        "constructor_declaration" | "compact_constructor_declaration" => {
            if let Some(name_node) = node.child_by_field_name("name") {
                let name = node_text(name_node, src).to_string();
                let start = first_non_annotation_line(node);
                let end = node.end_position().row + 1;
                let container = current_container(containers);
                push_symbol(
                    out,
                    name,
                    "CONSTRUCTOR",
                    start,
                    end,
                    line_at(lines, start),
                    container,
                    true,
                );
            }
        }
        "method_declaration" => {
            if let Some(name_node) = node.child_by_field_name("name") {
                let name = node_text(name_node, src).to_string();
                let start = first_non_annotation_line(node);
                let end = node.end_position().row + 1;
                let sym_kind = if has_java_test_annotation(node, src) {
                    "TEST"
                } else {
                    "METHOD"
                };
                let container = current_container(containers);
                push_symbol(
                    out,
                    name,
                    sym_kind,
                    start,
                    end,
                    line_at(lines, start),
                    container,
                    true,
                );
            }
        }
        "field_declaration" if has_java_static_final_modifiers(node, src) => {
            let mut fcur = node.walk();
            for child in node.children(&mut fcur) {
                if child.kind() == "variable_declarator" {
                    if let Some(name_node) = child.child_by_field_name("name") {
                        let name = node_text(name_node, src);
                        if name.len() >= 2
                            && name
                                .chars()
                                .all(|c| c.is_ascii_uppercase() || c.is_ascii_digit() || c == '_')
                        {
                            let start = first_non_annotation_line(node);
                            let end = node.end_position().row + 1;
                            push_symbol(
                                out,
                                name.to_string(),
                                "CONSTANT",
                                start,
                                end,
                                line_at(lines, start),
                                current_container(containers),
                                true,
                            );
                        }
                    }
                }
            }
        }
        _ => {}
    }

    let mut cursor = node.walk();
    for child in node.children(&mut cursor) {
        collect_java(child, src, lines, containers, out, depth + 1);
    }

    if pushed_container {
        containers.pop();
    }
}

fn collect_ts_js(
    node: Node<'_>,
    src: &[u8],
    lines: &[&str],
    containers: &mut Vec<String>,
    out: &mut Vec<ExtractedSymbol>,
    depth: usize,
) {
    if depth >= MAX_AST_DEPTH {
        return;
    }
    let kind = node.kind();
    let mut pushed_container = false;

    match kind {
        "class_declaration" | "abstract_class_declaration" => {
            if let Some(name_node) = node.child_by_field_name("name") {
                let name = node_text(name_node, src).to_string();
                let start = first_non_annotation_line(node);
                let end = node.end_position().row + 1;
                let container = current_container(containers);
                push_symbol(
                    out,
                    name.clone(),
                    "CLASS",
                    start,
                    end,
                    line_at(lines, start),
                    container.clone(),
                    !container.is_empty(),
                );
                containers.push(name);
                pushed_container = true;
            }
        }
        "interface_declaration" => {
            if let Some(name_node) = node.child_by_field_name("name") {
                let name = node_text(name_node, src).to_string();
                let start = node.start_position().row + 1;
                let end = node.end_position().row + 1;
                let container = current_container(containers);
                push_symbol(
                    out,
                    name.clone(),
                    "INTERFACE",
                    start,
                    end,
                    line_at(lines, start),
                    container.clone(),
                    !container.is_empty(),
                );
                containers.push(name);
                pushed_container = true;
            }
        }
        "type_alias_declaration" => {
            if let Some(name_node) = node.child_by_field_name("name") {
                let name = node_text(name_node, src).to_string();
                let start = node.start_position().row + 1;
                let end = node.end_position().row + 1;
                push_symbol(
                    out,
                    name,
                    "TYPE_ALIAS",
                    start,
                    end,
                    line_at(lines, start),
                    current_container(containers),
                    !containers.is_empty(),
                );
            }
        }
        "enum_declaration" => {
            if let Some(name_node) = node.child_by_field_name("name") {
                let name = node_text(name_node, src).to_string();
                let start = node.start_position().row + 1;
                let end = node.end_position().row + 1;
                push_symbol(
                    out,
                    name,
                    "ENUM",
                    start,
                    end,
                    line_at(lines, start),
                    current_container(containers),
                    !containers.is_empty(),
                );
            }
        }
        "function_declaration" | "generator_function_declaration" | "function_signature" => {
            if let Some(name_node) = node.child_by_field_name("name") {
                let name = node_text(name_node, src).to_string();
                let start = node.start_position().row + 1;
                let end = node.end_position().row + 1;
                push_symbol(
                    out,
                    name,
                    "FUNCTION",
                    start,
                    end,
                    line_at(lines, start),
                    current_container(containers),
                    !containers.is_empty(),
                );
            }
        }
        "method_definition" | "method_signature" => {
            if let Some(name_node) = node.child_by_field_name("name") {
                let name = node_text(name_node, src).to_string();
                if name != "constructor" || !containers.is_empty() {
                    let sym_kind = if name == "constructor" {
                        "CONSTRUCTOR"
                    } else {
                        "METHOD"
                    };
                    let start = node.start_position().row + 1;
                    let end = node.end_position().row + 1;
                    push_symbol(
                        out,
                        name,
                        sym_kind,
                        start,
                        end,
                        line_at(lines, start),
                        current_container(containers),
                        true,
                    );
                }
            }
        }
        "variable_declarator" => {
            if containers.is_empty() {
                if let Some(name_node) = node.child_by_field_name("name") {
                    if name_node.kind() == "identifier" {
                        if let Some(val) = node.child_by_field_name("value") {
                            let vk = val.kind();
                            if vk == "arrow_function" || vk == "function_expression" || vk == "function" {
                                let name = node_text(name_node, src).to_string();
                                let start = node.start_position().row + 1;
                                let end = node.end_position().row + 1;
                                push_symbol(
                                    out,
                                    name,
                                    "FUNCTION",
                                    start,
                                    end,
                                    line_at(lines, start),
                                    String::new(),
                                    false,
                                );
                            }
                        }
                    }
                }
            }
        }
        "call_expression" => {
            if let Some(func) = node.child_by_field_name("function") {
                let fname = node_text(func, src).trim();
                if fname == "test" || fname == "it" {
                    if let Some(args) = node.child_by_field_name("arguments") {
                        let mut acur = args.walk();
                        let first_str = args
                            .named_children(&mut acur)
                            .find(|c| c.kind() == "string" || c.kind() == "template_string");
                        if let Some(first_str) = first_str {
                            let raw = node_text(first_str, src);
                            let test_name = raw
                                .trim_matches(|c| c == '\'' || c == '"' || c == '`')
                                .to_string();
                            let start = node.start_position().row + 1;
                            let end = node.end_position().row + 1;
                            push_symbol(
                                out,
                                test_name,
                                "TEST",
                                start,
                                end,
                                line_at(lines, start),
                                String::new(),
                                false,
                            );
                        }
                    }
                }
            }
        }
        _ => {}
    }

    let mut cursor = node.walk();
    for child in node.children(&mut cursor) {
        collect_ts_js(child, src, lines, containers, out, depth + 1);
    }

    if pushed_container {
        containers.pop();
    }
}

fn collect_python(
    node: Node<'_>,
    src: &[u8],
    lines: &[&str],
    containers: &mut Vec<String>,
    out: &mut Vec<ExtractedSymbol>,
    depth: usize,
) {
    if depth >= MAX_AST_DEPTH {
        return;
    }
    let kind = node.kind();
    let mut pushed_container = false;

    match kind {
        "class_definition" => {
            if let Some(name_node) = node.child_by_field_name("name") {
                let name = node_text(name_node, src).to_string();
                let start = node.start_position().row + 1;
                let end = node.end_position().row + 1;
                let container = current_container(containers);
                push_symbol(
                    out,
                    name.clone(),
                    "CLASS",
                    start,
                    end,
                    line_at(lines, start),
                    container.clone(),
                    !container.is_empty(),
                );
                containers.push(name);
                pushed_container = true;
            }
        }
        "function_definition" => {
            if let Some(name_node) = node.child_by_field_name("name") {
                let name = node_text(name_node, src).to_string();
                let start = node.start_position().row + 1;
                let end = node.end_position().row + 1;
                let container = current_container(containers);
                let sym_kind = if name.starts_with("test_") {
                    "TEST"
                } else if !container.is_empty() {
                    "METHOD"
                } else {
                    "FUNCTION"
                };
                push_symbol(
                    out,
                    name,
                    sym_kind,
                    start,
                    end,
                    line_at(lines, start),
                    container.clone(),
                    !container.is_empty(),
                );
            }
        }
        _ => {}
    }

    let mut cursor = node.walk();
    for child in node.children(&mut cursor) {
        collect_python(child, src, lines, containers, out, depth + 1);
    }

    if pushed_container {
        containers.pop();
    }
}

fn collect_go(
    node: Node<'_>,
    src: &[u8],
    lines: &[&str],
    out: &mut Vec<ExtractedSymbol>,
    depth: usize,
) {
    if depth >= MAX_AST_DEPTH {
        return;
    }
    match node.kind() {
        "type_spec" => {
            if let Some(name_node) = node.child_by_field_name("name") {
                let name = node_text(name_node, src).to_string();
                let sym_kind = node
                    .child_by_field_name("type")
                    .map(|t| match t.kind() {
                        "interface_type" => "INTERFACE",
                        "struct_type" => "STRUCT",
                        _ => "TYPE_ALIAS",
                    })
                    .unwrap_or("TYPE_ALIAS");
                let start = node.start_position().row + 1;
                let end = node.end_position().row + 1;
                push_symbol(
                    out,
                    name,
                    sym_kind,
                    start,
                    end,
                    line_at(lines, start),
                    String::new(),
                    false,
                );
            }
        }
        "function_declaration" => {
            if let Some(name_node) = node.child_by_field_name("name") {
                let name = node_text(name_node, src).to_string();
                let start = node.start_position().row + 1;
                let end = node.end_position().row + 1;
                let sym_kind = if name.starts_with("Test") || name.starts_with("Benchmark") {
                    "TEST"
                } else {
                    "FUNCTION"
                };
                push_symbol(
                    out,
                    name,
                    sym_kind,
                    start,
                    end,
                    line_at(lines, start),
                    String::new(),
                    false,
                );
            }
        }
        "method_declaration" => {
            if let Some(name_node) = node.child_by_field_name("name") {
                let name = node_text(name_node, src).to_string();
                let recv = node
                    .child_by_field_name("receiver")
                    .map(|r| {
                        let inner = node_text(r, src).trim_matches(|c| c == '(' || c == ')').trim();
                        let without_generics = inner.split('[').next().unwrap_or(inner).trim();
                        without_generics
                            .split_whitespace()
                            .last()
                            .unwrap_or("")
                            .trim_start_matches('*')
                            .to_string()
                    })
                    .unwrap_or_default();
                let start = node.start_position().row + 1;
                let end = node.end_position().row + 1;
                push_symbol(
                    out,
                    name,
                    "METHOD",
                    start,
                    end,
                    line_at(lines, start),
                    recv,
                    true,
                );
            }
        }
        _ => {}
    }

    let mut cursor = node.walk();
    for child in node.children(&mut cursor) {
        collect_go(child, src, lines, out, depth + 1);
    }
}

fn collect_rust(
    node: Node<'_>,
    src: &[u8],
    lines: &[&str],
    containers: &mut Vec<String>,
    out: &mut Vec<ExtractedSymbol>,
    depth: usize,
) {
    if depth >= MAX_AST_DEPTH {
        return;
    }
    let mut pushed_container = false;

    match node.kind() {
        "struct_item" | "enum_item" | "trait_item" | "type_item" | "mod_item" => {
            if let Some(name_node) = node.child_by_field_name("name") {
                let name = node_text(name_node, src).to_string();
                let sym_kind = match node.kind() {
                    "struct_item" => "STRUCT",
                    "enum_item" => "ENUM",
                    "trait_item" => "TRAIT",
                    "type_item" => "TYPE_ALIAS",
                    "mod_item" => "MOD",
                    _ => "CLASS",
                };
                let start = node.start_position().row + 1;
                let end = node.end_position().row + 1;
                let container = current_container(containers);
                push_symbol(
                    out,
                    name.clone(),
                    sym_kind,
                    start,
                    end,
                    line_at(lines, start),
                    container.clone(),
                    !container.is_empty(),
                );
                if node.kind() == "trait_item" || node.kind() == "mod_item" {
                    containers.push(name);
                    pushed_container = true;
                }
            }
        }
        "impl_item" => {
            if let Some(ty) = node.child_by_field_name("type") {
                let raw = node_text(ty, src);
                let without_generics = raw.split('<').next().unwrap_or(raw).trim();
                let clean = without_generics
                    .trim_start_matches('&')
                    .trim()
                    .trim_start_matches("mut ")
                    .trim();
                let name = clean.rsplit("::").next().unwrap_or(clean).trim().to_string();
                if !name.is_empty() {
                    containers.push(name);
                    pushed_container = true;
                }
            }
        }
        "function_item" | "function_signature_item" => {
            if let Some(name_node) = node.child_by_field_name("name") {
                let name = node_text(name_node, src).to_string();
                let start = node.start_position().row + 1;
                let end = node.end_position().row + 1;
                let container = current_container(containers);
                let sym_kind = if has_rust_test_attribute(node, src) {
                    "TEST"
                } else if !container.is_empty() {
                    "METHOD"
                } else {
                    "FUNCTION"
                };
                push_symbol(
                    out,
                    name,
                    sym_kind,
                    start,
                    end,
                    line_at(lines, start),
                    container.clone(),
                    !container.is_empty(),
                );
            }
        }
        "const_item" | "static_item" => {
            if let Some(name_node) = node.child_by_field_name("name") {
                let name = node_text(name_node, src).to_string();
                let start = node.start_position().row + 1;
                let end = node.end_position().row + 1;
                push_symbol(
                    out,
                    name,
                    "CONSTANT",
                    start,
                    end,
                    line_at(lines, start),
                    current_container(containers),
                    !containers.is_empty(),
                );
            }
        }
        _ => {}
    }

    let mut cursor = node.walk();
    for child in node.children(&mut cursor) {
        collect_rust(child, src, lines, containers, out, depth + 1);
    }

    if pushed_container {
        containers.pop();
    }
}

fn find_c_declarator_name<'a>(node: Node<'_>, src: &'a [u8], depth: usize) -> Option<&'a str> {
    if depth >= MAX_AST_DEPTH {
        return None;
    }
    match node.kind() {
        "identifier" | "field_identifier" | "qualified_identifier" | "destructor_name" => {
            Some(node_text(node, src))
        }
        _ => {
            if let Some(inner) = node.child_by_field_name("declarator") {
                if let Some(found) = find_c_declarator_name(inner, src, depth + 1) {
                    return Some(found);
                }
            }
            let mut cursor = node.walk();
            for child in node.children(&mut cursor) {
                if let Some(found) = find_c_declarator_name(child, src, depth + 1) {
                    return Some(found);
                }
            }
            None
        }
    }
}

fn collect_c_cpp(
    node: Node<'_>,
    src: &[u8],
    lines: &[&str],
    containers: &mut Vec<String>,
    out: &mut Vec<ExtractedSymbol>,
    depth: usize,
) {
    if depth >= MAX_AST_DEPTH {
        return;
    }
    let mut pushed_container = false;

    match node.kind() {
        "struct_specifier" | "class_specifier" | "enum_specifier" | "namespace_definition" => {
            if node.child_by_field_name("body").is_some() {
                if let Some(name_node) = node.child_by_field_name("name") {
                    let name = node_text(name_node, src).to_string();
                    let sym_kind = match node.kind() {
                        "enum_specifier" => "ENUM",
                        _ => "CLASS",
                    };
                    let start = node.start_position().row + 1;
                    let end = node.end_position().row + 1;
                    let container = current_container(containers);
                    push_symbol(
                        out,
                        name.clone(),
                        sym_kind,
                        start,
                        end,
                        line_at(lines, start),
                        container.clone(),
                        !container.is_empty(),
                    );
                    containers.push(name);
                    pushed_container = true;
                }
            }
        }
        "function_definition" => {
            if let Some(decl) = node.child_by_field_name("declarator") {
                if let Some(name) = find_c_declarator_name(decl, src, depth + 1) {
                    let start = node.start_position().row + 1;
                    let end = node.end_position().row + 1;
                    let container = current_container(containers);
                    let sym_kind = if container.is_empty() { "FUNCTION" } else { "METHOD" };
                    push_symbol(
                        out,
                        name.to_string(),
                        sym_kind,
                        start,
                        end,
                        line_at(lines, start),
                        container.clone(),
                        !container.is_empty(),
                    );
                }
            }
        }
        _ => {}
    }

    let mut cursor = node.walk();
    for child in node.children(&mut cursor) {
        collect_c_cpp(child, src, lines, containers, out, depth + 1);
    }

    if pushed_container {
        containers.pop();
    }
}

fn collect_csharp(
    node: Node<'_>,
    src: &[u8],
    lines: &[&str],
    containers: &mut Vec<String>,
    out: &mut Vec<ExtractedSymbol>,
    depth: usize,
) {
    if depth >= MAX_AST_DEPTH {
        return;
    }
    let mut pushed_container = false;

    match node.kind() {
        "class_declaration"
        | "struct_declaration"
        | "interface_declaration"
        | "record_declaration"
        | "enum_declaration" => {
            if let Some(name_node) = node.child_by_field_name("name") {
                let name = node_text(name_node, src).to_string();
                let sym_kind = match node.kind() {
                    "interface_declaration" => "INTERFACE",
                    "record_declaration" => "RECORD",
                    "enum_declaration" => "ENUM",
                    _ => "CLASS",
                };
                let start = first_non_annotation_line(node);
                let end = node.end_position().row + 1;
                let container = current_container(containers);
                push_symbol(
                    out,
                    name.clone(),
                    sym_kind,
                    start,
                    end,
                    line_at(lines, start),
                    container.clone(),
                    !container.is_empty(),
                );
                containers.push(name);
                pushed_container = true;
            }
        }
        "constructor_declaration" | "method_declaration" => {
            if let Some(name_node) = node.child_by_field_name("name") {
                let name = node_text(name_node, src).to_string();
                let start = first_non_annotation_line(node);
                let end = node.end_position().row + 1;
                let sym_kind = if node.kind() == "constructor_declaration" {
                    "CONSTRUCTOR"
                } else {
                    "METHOD"
                };
                push_symbol(
                    out,
                    name,
                    sym_kind,
                    start,
                    end,
                    line_at(lines, start),
                    current_container(containers),
                    true,
                );
            }
        }
        _ => {}
    }

    let mut cursor = node.walk();
    for child in node.children(&mut cursor) {
        collect_csharp(child, src, lines, containers, out, depth + 1);
    }

    if pushed_container {
        containers.pop();
    }
}

fn collect_css(
    node: Node<'_>,
    src: &[u8],
    lines: &[&str],
    out: &mut Vec<ExtractedSymbol>,
    depth: usize,
) {
    if depth >= MAX_AST_DEPTH {
        return;
    }
    match node.kind() {
        "keyframes_statement" => {
            let mut cursor = node.walk();
            let name = node
                .named_children(&mut cursor)
                .find(|c| c.kind() == "keyframes_name");
            if let Some(name) = name {
                let start = node.start_position().row + 1;
                let end = node.end_position().row + 1;
                push_symbol(
                    out,
                    node_text(name, src).to_string(),
                    "KEYFRAMES",
                    start,
                    end,
                    line_at(lines, start),
                    String::new(),
                    false,
                );
            }
        }
        "rule_set" => {
            let mut cursor = node.walk();
            let sel = node
                .named_children(&mut cursor)
                .find(|c| c.kind() == "selectors");
            if let Some(sel) = sel {
                let text = truncate_sig(node_text(sel, src));
                let start = node.start_position().row + 1;
                let end = node.end_position().row + 1;
                push_symbol(
                    out,
                    text,
                    "SELECTOR",
                    start,
                    end,
                    line_at(lines, start),
                    String::new(),
                    false,
                );
            }
        }
        "declaration" => {
            let mut cursor = node.walk();
            let prop = node
                .named_children(&mut cursor)
                .find(|c| c.kind() == "property_name");
            if let Some(prop) = prop {
                let name = node_text(prop, src).trim();
                if name.starts_with("--") {
                    let start = node.start_position().row + 1;
                    let end = node.end_position().row + 1;
                    push_symbol(
                        out,
                        name.to_string(),
                        "CONSTANT",
                        start,
                        end,
                        line_at(lines, start),
                        String::new(),
                        true,
                    );
                }
            }
        }
        _ => {}
    }

    let mut cursor = node.walk();
    for child in node.children(&mut cursor) {
        collect_css(child, src, lines, out, depth + 1);
    }
}

fn collect_json(
    node: Node<'_>,
    src: &[u8],
    lines: &[&str],
    containers: &mut Vec<String>,
    out: &mut Vec<ExtractedSymbol>,
    depth: usize,
) {
    if depth >= MAX_AST_DEPTH {
        return;
    }
    if node.kind() == "pair" && containers.len() < 2 {
        if let Some(key_node) = node.child_by_field_name("key") {
            let key = node_text(key_node, src).trim_matches('"').to_string();
            let start = node.start_position().row + 1;
            let end = node.end_position().row + 1;
            let container = current_container(containers);
            push_symbol(
                out,
                key.clone(),
                "KEY",
                start,
                end,
                line_at(lines, start),
                container.clone(),
                !container.is_empty(),
            );
            containers.push(key);
            if let Some(val) = node.child_by_field_name("value") {
                collect_json(val, src, lines, containers, out, depth + 1);
            }
            containers.pop();
            return;
        }
    }

    let mut cursor = node.walk();
    for child in node.children(&mut cursor) {
        collect_json(child, src, lines, containers, out, depth + 1);
    }
}

fn is_comment_or_string_node(kind: &str) -> bool {
    kind.contains("comment")
        || kind.contains("string")
        || kind.contains("text_block")
        || kind == "character_literal"
        || kind == "char_literal"
        || kind == "raw_string_literal"
        || kind == "interpreted_string_literal"
}

fn collect_identifiers(node: Node<'_>, src: &[u8], out: &mut BTreeSet<String>, depth: usize) {
    if depth >= MAX_AST_DEPTH || out.len() >= MAX_IDENTIFIERS {
        return;
    }
    let kind = node.kind();
    if is_comment_or_string_node(kind) {
        return;
    }
    if node.child_count() == 0 {
        let is_ident = kind.contains("identifier")
            || kind == "type_identifier"
            || kind == "property_identifier"
            || kind == "field_identifier"
            || kind == "shorthand_property_identifier";
        if is_ident {
            let text = node_text(node, src).trim();
            if text.len() >= 2 && text.len() <= 128 {
                out.insert(text.to_string());
            }
        }
        return;
    }

    let mut cursor = node.walk();
    for child in node.children(&mut cursor) {
        collect_identifiers(child, src, out, depth + 1);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extracts_java_ast_and_ignores_text_blocks_and_comments() {
        let code = r#"
package demo;

public class Widget {
    public static final int MAX_SIZE = 10;

    public Widget(
        int size,
        String name) {
        String text = """
            { not a brace } bracedHelper()
            """;
    }

    @Test
    public void verifiesWidget() {
        // ghostHelper()
        realHelper();
    }
}
"#;
        let resp = extract(&AstExtractRequest {
            ext: "java".to_string(),
            content: code.to_string(),
            include_identifiers: true,
        });
        assert!(resp.supported);
        assert!(resp.symbols.iter().any(|s| s.name == "Widget" && s.kind == "CLASS"));
        assert!(resp
            .symbols
            .iter()
            .any(|s| s.name == "Widget" && s.kind == "CONSTRUCTOR" && s.container_name == "Widget"));
        assert!(resp
            .symbols
            .iter()
            .any(|s| s.name == "verifiesWidget" && s.kind == "TEST" && s.container_name == "Widget"));
        assert!(resp.symbols.iter().any(|s| s.name == "MAX_SIZE" && s.kind == "CONSTANT"));
        assert!(resp.identifiers.iter().any(|i| i == "realHelper"));
        assert!(!resp.identifiers.iter().any(|i| i == "bracedHelper"));
        assert!(!resp.identifiers.iter().any(|i| i == "ghostHelper"));
    }

    #[test]
    fn extracts_ts_python_go_rust() {
        let ts = extract(&AstExtractRequest {
            ext: "ts".to_string(),
            content: "export interface Item { id: string }\nexport const fmt = (x: Item) => x.id;\ntest('works', () => {});\n".to_string(),
            include_identifiers: false,
        });
        assert!(ts.symbols.iter().any(|s| s.name == "Item" && s.kind == "INTERFACE"));
        assert!(ts.symbols.iter().any(|s| s.name == "fmt" && s.kind == "FUNCTION"));
        assert!(ts.symbols.iter().any(|s| s.name == "works" && s.kind == "TEST"));

        let py = extract(&AstExtractRequest {
            ext: "py".to_string(),
            content: "class Worker:\n    async def run(self):\n        return 1\ndef test_ok():\n    assert True\n".to_string(),
            include_identifiers: true,
        });
        assert!(py.symbols.iter().any(|s| s.name == "Worker" && s.kind == "CLASS"));
        assert!(py.symbols.iter().any(|s| s.name == "run" && s.kind == "METHOD" && s.container_name == "Worker"));
        assert!(py.symbols.iter().any(|s| s.name == "test_ok" && s.kind == "TEST"));

        let go = extract(&AstExtractRequest {
            ext: "go".to_string(),
            content: "package main\ntype Server struct{}\nfunc (s *Server) Start() {}\n".to_string(),
            include_identifiers: false,
        });
        assert!(go.symbols.iter().any(|s| s.name == "Server" && s.kind == "STRUCT"));
        assert!(go.symbols.iter().any(|s| s.name == "Start" && s.kind == "METHOD" && s.container_name == "Server"));

        let rs = extract(&AstExtractRequest {
            ext: "rs".to_string(),
            content: "pub struct Engine;\nimpl Engine {\n    pub async fn tick(&self) {}\n}\n#[test]\nfn checks() {}\n".to_string(),
            include_identifiers: false,
        });
        assert!(rs.symbols.iter().any(|s| s.name == "Engine" && s.kind == "STRUCT"));
        assert!(rs.symbols.iter().any(|s| s.name == "tick" && s.kind == "METHOD" && s.container_name == "Engine"));
        assert!(rs.symbols.iter().any(|s| s.name == "checks" && s.kind == "TEST"));
    }

    #[test]
    fn deeply_nested_input_does_not_overflow_stack() {
        let mut nested = String::from("const x = ");
        for _ in 0..400 {
            nested.push('(');
        }
        nested.push_str("deepValue");
        for _ in 0..400 {
            nested.push(')');
        }
        nested.push(';');
        let resp = extract(&AstExtractRequest {
            ext: "js".to_string(),
            content: nested,
            include_identifiers: true,
        });
        assert!(resp.supported);
    }

    #[test]
    fn extracts_all_languages_accurately_and_avoids_java_false_positives() {
        // Java: @TestOnly must NOT be tagged TEST; "static final" inside string must NOT be tagged CONSTANT
        let java = extract(&AstExtractRequest {
            ext: "java".to_string(),
            content: r#"
class Guard {
    private String FAKE_CONST = "static final";
    @TestOnly
    void helperOnly() {}
    @org.junit.jupiter.api.ParameterizedTest
    void runsParam() {}
}
"#
            .to_string(),
            include_identifiers: false,
        });
        assert!(!java.symbols.iter().any(|s| s.name == "FAKE_CONST" && s.kind == "CONSTANT"));
        assert!(java.symbols.iter().any(|s| s.name == "helperOnly" && s.kind == "METHOD"));
        assert!(java.symbols.iter().any(|s| s.name == "runsParam" && s.kind == "TEST"));

        // Go generic receiver & Rust qualified generic impl
        let go = extract(&AstExtractRequest {
            ext: "go".to_string(),
            content: "package p\ntype Store[K comparable, V any] struct{}\nfunc (s *Store[K, V]) Get(k K) V { var z V; return z }\n".to_string(),
            include_identifiers: false,
        });
        assert!(go.symbols.iter().any(|s| s.name == "Get" && s.container_name == "Store"));

        let rs = extract(&AstExtractRequest {
            ext: "rs".to_string(),
            content: "impl<T> crate::Cache<T> { fn get(&self) {} }\n#[tokio::test]\nasync fn works() {}\n".to_string(),
            include_identifiers: false,
        });
        assert!(rs.symbols.iter().any(|s| s.name == "get" && s.container_name == "Cache"));
        assert!(rs.symbols.iter().any(|s| s.name == "works" && s.kind == "TEST"));

        // C, C++, C#, CSS, JSON, TSX
        let c_res = extract(&AstExtractRequest {
            ext: "c".to_string(),
            content: "struct Node { int v; };\nint compute(int x) { return x; }\n".to_string(),
            include_identifiers: false,
        });
        assert!(c_res.symbols.iter().any(|s| s.name == "Node"));
        assert!(c_res.symbols.iter().any(|s| s.name == "compute" && s.kind == "FUNCTION"));

        let cpp = extract(&AstExtractRequest {
            ext: "cpp".to_string(),
            content: "namespace core { class Engine { public: void tick() {} }; }\n".to_string(),
            include_identifiers: false,
        });
        assert!(cpp.symbols.iter().any(|s| s.name == "Engine" && s.container_name == "core"));
        assert!(cpp.symbols.iter().any(|s| s.name == "tick" && s.container_name == "Engine" && s.kind == "METHOD"));

        let cs = extract(&AstExtractRequest {
            ext: "cs".to_string(),
            content: "public record Item(int Id);\npublic class Service { public Service() {} public void Run() {} }\n".to_string(),
            include_identifiers: false,
        });
        assert!(
            cs.symbols.iter().any(|s| s.name == "Item" && s.kind == "RECORD"),
            "cs symbols: {:?}",
            cs.symbols
        );
        assert!(cs.symbols.iter().any(|s| s.name == "Service" && s.kind == "CONSTRUCTOR"));
        assert!(cs.symbols.iter().any(|s| s.name == "Run" && s.kind == "METHOD" && s.container_name == "Service"));

        let css = extract(&AstExtractRequest {
            ext: "css".to_string(),
            content: "@keyframes fadeIn { from { opacity: 0; } }\n:root { --accent: #333; }\n.card { color: var(--accent); }\n".to_string(),
            include_identifiers: false,
        });
        assert!(css.symbols.iter().any(|s| s.name == "fadeIn" && s.kind == "KEYFRAMES"));
        assert!(css.symbols.iter().any(|s| s.name == "--accent" && s.kind == "CONSTANT"));
        assert!(css.symbols.iter().any(|s| s.name == ".card" && s.kind == "SELECTOR"));

        let json = extract(&AstExtractRequest {
            ext: "json".to_string(),
            content: r#"{"scripts":{"build":"vite build"}}"#.to_string(),
            include_identifiers: false,
        });
        assert!(json.symbols.iter().any(|s| s.name == "scripts" && s.kind == "KEY"));
        assert!(json.symbols.iter().any(|s| s.name == "build" && s.container_name == "scripts"));

        let tsx = extract(&AstExtractRequest {
            ext: "tsx".to_string(),
            content: "export const Button = () => <button>ok</button>;\n".to_string(),
            include_identifiers: false,
        });
        assert!(tsx.symbols.iter().any(|s| s.name == "Button" && s.kind == "FUNCTION"));
    }
}
