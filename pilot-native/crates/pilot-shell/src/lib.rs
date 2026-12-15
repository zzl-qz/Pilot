use serde::{Deserialize, Serialize};
use std::collections::BTreeSet;
use tree_sitter::{Node, Parser};

const MAX_AST_DEPTH: usize = 256;
const MAX_AST_NODES: usize = 100_000;
const MAX_COMMAND_BYTES: usize = 512 * 1024;

#[derive(Deserialize)]
pub struct ShellAnalyzeRequest {
    pub command: String,
}

#[derive(Serialize)]
pub struct ShellAnalyzeResponse {
    pub parsed: bool,
    pub depth_exceeded: bool,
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
    visited_nodes: usize,
    depth_exceeded: bool,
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

/// Unquotes literal bash quoting/escaping (`ev'a'l`, `e\val`, `""eval`) to expose obfuscated command names.
fn unquote_shell_word(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut chars = raw.trim().chars().peekable();
    let mut in_single = false;
    let mut in_double = false;
    while let Some(ch) = chars.next() {
        if in_single {
            if ch == '\'' {
                in_single = false;
            } else {
                out.push(ch);
            }
            continue;
        }
        if in_double {
            if ch == '"' {
                in_double = false;
            } else if ch == '\\' {
                if let Some(&next) = chars.peek() {
                    if matches!(next, '"' | '\\' | '$' | '`') {
                        out.push(chars.next().unwrap());
                        continue;
                    }
                }
                out.push(ch);
            } else {
                out.push(ch);
            }
            continue;
        }
        match ch {
            '\'' => in_single = true,
            '"' => in_double = true,
            '\\' => {
                if let Some(next) = chars.next() {
                    out.push(next);
                }
            }
            _ => out.push(ch),
        }
    }
    out
}

fn is_eval_or_source_name(word: &str) -> bool {
    let leaf = word.rsplit(['/', '\\']).next().unwrap_or(word);
    matches!(leaf, "eval" | "source" | "." | "exec")
}

fn inspect_command_wrapper(node: Node<'_>, src: &[u8], wrapper: &str, out: &mut Findings) {
    let mut cursor = node.walk();
    let mut past_flags = false;
    for child in node.children_by_field_name("argument", &mut cursor) {
        let arg = unquote_shell_word(node_text(child, src));
        if arg.is_empty() {
            continue;
        }
        if !past_flags && arg == "--" {
            past_flags = true;
            continue;
        }
        if !past_flags && arg.starts_with('-') {
            if wrapper == "command" && (arg == "-v" || arg == "-V") {
                return;
            }
            continue;
        }
        if is_eval_or_source_name(&arg) {
            out.has_eval_or_source = true;
        }
        out.command_names.insert(arg);
        break;
    }
}

fn walk(node: Node<'_>, src: &[u8], out: &mut Findings, depth: usize) {
    out.visited_nodes += 1;
    if depth >= MAX_AST_DEPTH || out.visited_nodes > MAX_AST_NODES {
        out.depth_exceeded = true;
        return;
    }
    match node.kind() {
        "command_substitution" => out.has_command_substitution = true,
        "process_substitution" => out.has_process_substitution = true,
        "subshell" => out.has_subshell = true,
        "ansi_c_string" => out.has_ansi_c_string = true,
        "command" => {
            if let Some(name_node) = node.child_by_field_name("name") {
                let normalized = unquote_shell_word(node_text(name_node, src));
                if !normalized.is_empty() {
                    if is_eval_or_source_name(&normalized) {
                        out.has_eval_or_source = true;
                    }
                    let leaf = normalized.rsplit(['/', '\\']).next().unwrap_or(&normalized);
                    if matches!(leaf, "command" | "builtin") {
                        inspect_command_wrapper(node, src, leaf, out);
                    }
                    out.command_names.insert(normalized);
                }
            }
        }
        "&" => {
            if let Some(parent) = node.parent() {
                if matches!(
                    parent.kind(),
                    "program"
                        | "list"
                        | "compound_statement"
                        | "subshell"
                        | "do_group"
                        | "if_statement"
                        | "elif_clause"
                        | "else_clause"
                        | "case_item"
                ) {
                    out.has_background = true;
                }
            }
        }
        _ => {}
    }

    let mut cursor = node.walk();
    for child in node.children(&mut cursor) {
        if out.depth_exceeded {
            return;
        }
        walk(child, src, out, depth + 1);
    }
}

fn unparsed_response() -> ShellAnalyzeResponse {
    ShellAnalyzeResponse {
        parsed: false,
        depth_exceeded: false,
        has_syntax_error: true,
        has_command_substitution: false,
        has_process_substitution: false,
        has_subshell: false,
        has_ansi_c_string: false,
        has_background: false,
        has_eval_or_source: false,
        command_names: Vec::new(),
    }
}

pub fn analyze(req: &ShellAnalyzeRequest) -> ShellAnalyzeResponse {
    if req.command.len() > MAX_COMMAND_BYTES || req.command.contains('\0') {
        return unparsed_response();
    }

    let mut parser = Parser::new();
    let lang: tree_sitter::Language = tree_sitter_bash::LANGUAGE.into();
    if parser.set_language(&lang).is_err() {
        return unparsed_response();
    }

    let Some(tree) = parser.parse(&req.command, None) else {
        return unparsed_response();
    };

    let root = tree.root_node();
    let mut findings = Findings::default();
    walk(root, req.command.as_bytes(), &mut findings, 0);

    ShellAnalyzeResponse {
        parsed: true,
        depth_exceeded: findings.depth_exceeded,
        has_syntax_error: root.has_error() || findings.depth_exceeded,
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

    #[test]
    fn flags_depth_exceeded_fail_closed_on_deeply_nested_shell_ast() {
        let deep = format!("{}echo $'hi'{}", "(".repeat(280), ")".repeat(280));
        let res = analyze(&ShellAnalyzeRequest { command: deep });
        assert!(res.depth_exceeded);
        assert!(res.has_syntax_error);
    }

    #[test]
    fn catches_backticks_heredoc_obfuscated_eval_exec_source_and_compound_background() {
        // Backticks inside double quotes & nested expansions
        let bt = analyze(&ShellAnalyzeRequest {
            command: r#"echo "hello `whoami`""#.to_string(),
        });
        assert!(bt.parsed);
        assert!(bt.has_command_substitution);
        assert!(bt.command_names.iter().any(|c| c == "whoami"));

        // Unquoted heredoc executes command substitution; quoted heredoc does not
        let unquoted_hd = analyze(&ShellAnalyzeRequest {
            command: "cat <<EOF\n$(id)\nEOF\n".to_string(),
        });
        assert!(unquoted_hd.has_command_substitution);

        let quoted_hd = analyze(&ShellAnalyzeRequest {
            command: "cat <<'EOF'\n$(id)\nEOF\n".to_string(),
        });
        assert!(!quoted_hd.has_command_substitution);

        // Obfuscated eval / exec / source / dot via quoting, backslash, and builtin/command wrappers
        for cmd in [
            r#"ev'a'l "id""#,
            r#"e\val "id""#,
            r#"""eval "id""#,
            r#"ex"e"c /bin/sh"#,
            r#"\source /tmp/x.sh"#,
            r#"'.' /tmp/x.sh"#,
            r#"builtin eval "id""#,
            r#"command -- eval "id""#,
        ] {
            let res = analyze(&ShellAnalyzeRequest {
                command: cmd.to_string(),
            });
            assert!(res.has_eval_or_source, "expected eval/source flag for: {cmd}");
        }

        // `command -v eval` is a benign lookup, not execution
        let lookup = analyze(&ShellAnalyzeRequest {
            command: "command -v eval".to_string(),
        });
        assert!(!lookup.has_eval_or_source);

        // Compound statement backgrounding `{ sleep 5 & }` vs stderr redirection `2>&1`
        let bg = analyze(&ShellAnalyzeRequest {
            command: "{ sleep 5 & }".to_string(),
        });
        assert!(bg.has_background);

        let redir = analyze(&ShellAnalyzeRequest {
            command: "ls /tmp 2>&1".to_string(),
        });
        assert!(!redir.has_background);

        // NUL byte rejected fail-closed
        let nul = analyze(&ShellAnalyzeRequest {
            command: "echo hi\0rm -rf /".to_string(),
        });
        assert!(!nul.parsed);
        assert!(nul.has_syntax_error);
    }
}
