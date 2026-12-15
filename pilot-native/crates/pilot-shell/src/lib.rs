use serde::{Deserialize, Serialize};
use std::collections::BTreeSet;
use tree_sitter::{Node, Parser};

const MAX_AST_DEPTH: usize = 256;
const MAX_COMMAND_BYTES: usize = 512 * 1024;

#[derive(Deserialize)]
pub struct ShellAnalyzeRequest {
    pub command: String,
}

#[derive(Serialize)]
pub struct ShellAnalyzeResponse {
    pub parsed: bool,
    pub has_syntax_error: bool,
    pub has_command_substitution: bool,
    pub has_process_substitution: bool,
    pub has_subshell: bool,
    pub has_ansi_c_string: bool,
    pub has_background: bool,
    pub has_eval_or_source: bool,
    pub command_names: Vec<String>,
}

#[derive(Default)]
struct Findings {
    has_command_substitution: bool,
    has_process_substitution: bool,
    has_subshell: bool,
    has_ansi_c_string: bool,
    has_background: bool,
    has_eval_or_source: bool,
    command_names: BTreeSet<String>,
}

fn node_text<'a>(node: Node<'_>, src: &'a [u8]) -> &'a str {
    node.utf8_text(src).unwrap_or("")
}

fn walk(node: Node<'_>, src: &[u8], out: &mut Findings, depth: usize) {
    if depth >= MAX_AST_DEPTH {
        return;
    }
    match node.kind() {
        "command_substitution" => out.has_command_substitution = true,
        "process_substitution" => out.has_process_substitution = true,
        "subshell" => out.has_subshell = true,
        "ansi_c_string" => out.has_ansi_c_string = true,
        "command" => {
            if let Some(name_node) = node.child_by_field_name("name") {
                let raw = node_text(name_node, src).trim().trim_matches(|c| c == '\'' || c == '"');
                if !raw.is_empty() {
                    let leaf = raw.rsplit(['/', '\\']).next().unwrap_or(raw);
                    if matches!(leaf, "eval" | "source" | "." | "exec") {
                        out.has_eval_or_source = true;
                    }
                    out.command_names.insert(raw.to_string());
                }
            }
        }
        "&" => {
            if let Some(parent) = node.parent() {
                if parent.kind() == "list" || parent.kind() == "program" {
                    out.has_background = true;
                }
            }
        }
        _ => {}
    }

    let mut cursor = node.walk();
    for child in node.children(&mut cursor) {
        walk(child, src, out, depth + 1);
    }
}

pub fn analyze(req: &ShellAnalyzeRequest) -> ShellAnalyzeResponse {
    if req.command.len() > MAX_COMMAND_BYTES {
        return ShellAnalyzeResponse {
            parsed: false,
            has_syntax_error: true,
            has_command_substitution: false,
            has_process_substitution: false,
            has_subshell: false,
            has_ansi_c_string: false,
            has_background: false,
            has_eval_or_source: false,
            command_names: Vec::new(),
        };
    }

    let mut parser = Parser::new();
    let lang: tree_sitter::Language = tree_sitter_bash::LANGUAGE.into();
    if parser.set_language(&lang).is_err() {
        return ShellAnalyzeResponse {
            parsed: false,
            has_syntax_error: true,
            has_command_substitution: false,
            has_process_substitution: false,
            has_subshell: false,
            has_ansi_c_string: false,
            has_background: false,
            has_eval_or_source: false,
            command_names: Vec::new(),
        };
    }

    let Some(tree) = parser.parse(&req.command, None) else {
        return ShellAnalyzeResponse {
            parsed: false,
            has_syntax_error: true,
            has_command_substitution: false,
            has_process_substitution: false,
            has_subshell: false,
            has_ansi_c_string: false,
            has_background: false,
            has_eval_or_source: false,
            command_names: Vec::new(),
        };
    };

    let root = tree.root_node();
    let mut findings = Findings::default();
    walk(root, req.command.as_bytes(), &mut findings, 0);

    ShellAnalyzeResponse {
        parsed: true,
        has_syntax_error: root.has_error(),
        has_command_substitution: findings.has_command_substitution,
        has_process_substitution: findings.has_process_substitution,
        has_subshell: findings.has_subshell,
        has_ansi_c_string: findings.has_ansi_c_string,
        has_background: findings.has_background,
        has_eval_or_source: findings.has_eval_or_source,
        command_names: findings.command_names.into_iter().collect(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn detects_hidden_substitutions_ansi_c_and_eval_in_bash_ast() {
        let sub = analyze(&ShellAnalyzeRequest {
            command: r#"echo "prefix $(id) suffix""#.to_string(),
        });
        assert!(sub.parsed);
        assert!(sub.has_command_substitution);
        assert!(sub.command_names.iter().any(|c| c == "id"));

        let ansi = analyze(&ShellAnalyzeRequest {
            command: r#"echo $'hello\nrm -rf /'"#.to_string(),
        });
        assert!(ansi.has_ansi_c_string);

        let proc_sub = analyze(&ShellAnalyzeRequest {
            command: "diff <(ls a) <(ls b)".to_string(),
        });
        assert!(proc_sub.has_process_substitution);

        let safe = analyze(&ShellAnalyzeRequest {
            command: "git status -s && rg -n 'TODO' src/".to_string(),
        });
        assert!(safe.parsed);
        assert!(!safe.has_command_substitution);
        assert!(!safe.has_process_substitution);
        assert!(!safe.has_ansi_c_string);
        assert!(!safe.has_background);
        assert!(!safe.has_eval_or_source);
        assert!(safe.command_names.iter().any(|c| c == "git"));
        assert!(safe.command_names.iter().any(|c| c == "rg"));
    }

    #[test]
    fn ignores_substitutions_inside_single_quotes() {
        let quoted = analyze(&ShellAnalyzeRequest {
            command: "echo '$(whoami)'".to_string(),
        });
        assert!(quoted.parsed);
        assert!(!quoted.has_command_substitution);
    }
}
