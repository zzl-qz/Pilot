use crate::{is_readonly_find_args, is_readonly_git_args, node_text, Findings, MAX_AST_DEPTH, MAX_AST_NODES};
use tree_sitter::{Node, Parser};

/// Unquotes PowerShell literal quoting and backtick-obfuscation (e.g. ``I`Ex`` -> `IEx`, `'Remove-Item'` -> `Remove-Item`).
pub fn unquote_ps_word(raw: &str) -> String {
    let trimmed = raw.trim();
    let mut out = String::with_capacity(trimmed.len());
    let mut chars = trimmed.chars().peekable();
    let mut in_single = false;
    let mut in_double = false;
    while let Some(ch) = chars.next() {
        if in_single {
            if ch == '\'' {
                if chars.peek() == Some(&'\'') {
                    out.push(chars.next().unwrap());
                } else {
                    in_single = false;
                }
            } else {
                out.push(ch);
            }
            continue;
        }
        if in_double {
            if ch == '"' {
                in_double = false;
            } else if ch == '`' {
                if let Some(next) = chars.next() {
                    out.push(next);
                }
            } else {
                out.push(ch);
            }
            continue;
        }
        match ch {
            '\'' => in_single = true,
            '"' => in_double = true,
            '`' => {
                if let Some(next) = chars.next() {
                    out.push(next);
                }
            }
            _ => out.push(ch),
        }
    }
    out
}

fn ps_leaf_lower(word: &str) -> String {
    let leaf = word.rsplit(['/', '\\']).next().unwrap_or(word);
    leaf.to_ascii_lowercase()
}

fn is_ps_eval_or_source(lower: &str) -> bool {
    matches!(
        lower,
        "invoke-expression"
            | "iex"
            | "invoke-command"
            | "icm"
            | "invoke-scriptblock"
            | "."
    )
}

fn is_ps_write_or_elevation(lower: &str) -> bool {
    matches!(
        lower,
        "start-process"
            | "saps"
            | "start"
            | "runas"
            | "runas.exe"
            | "sudo"
            | "gsudo"
            | "set-content"
            | "sc"
            | "add-content"
            | "ac"
            | "out-file"
            | "new-item"
            | "ni"
            | "remove-item"
            | "rm"
            | "ri"
            | "del"
            | "erase"
            | "rd"
            | "rmdir"
            | "move-item"
            | "mi"
            | "mv"
            | "copy-item"
            | "ci"
            | "cp"
            | "rename-item"
            | "rni"
            | "clear-content"
            | "clc"
            | "set-item"
            | "si"
            | "set-itemproperty"
            | "sp"
            | "new-itemproperty"
            | "remove-itemproperty"
            | "rp"
            | "set-variable"
            | "sv"
            | "new-variable"
            | "nv"
            | "remove-variable"
            | "rv"
            | "clear-variable"
            | "clv"
            | "set-alias"
            | "sal"
            | "set-executionpolicy"
            | "invoke-webrequest"
            | "iwr"
            | "invoke-restmethod"
            | "irm"
            | "curl"
            | "wget"
            | "start-job"
            | "sajb"
            | "stop-process"
            | "spps"
            | "kill"
            | "stop-service"
            | "restart-service"
            | "restart-computer"
            | "stop-computer"
            | "register-scheduledtask"
            | "powershell"
            | "powershell.exe"
            | "pwsh"
            | "pwsh.exe"
            | "cmd"
            | "cmd.exe"
            | "wscript"
            | "wscript.exe"
            | "cscript"
            | "cscript.exe"
            | "mshta"
            | "mshta.exe"
            | "rundll32"
            | "rundll32.exe"
            | "reg"
            | "reg.exe"
            | "sc.exe"
            | "net"
            | "net.exe"
            | "schtasks"
            | "schtasks.exe"
            | "icacls"
            | "icacls.exe"
            | "takeown"
            | "takeown.exe"
            | "format-volume"
            | "tee-object"
            | "tee"
    )
}

fn is_ps_readonly_command(lower: &str, args: &[String]) -> bool {
    if lower == "git" || lower == "git.exe" {
        return is_readonly_git_args(args);
    }
    if lower == "find" {
        return is_readonly_find_args(args);
    }
    if lower == "sort" {
        return !args
            .iter()
            .any(|a| a == "-o" || a.starts_with("-o") || a.starts_with("--output"));
    }
    if lower == "rg" || lower == "rg.exe" {
        return !args.iter().any(|a| {
            matches!(a.as_str(), "--pre" | "--pre-glob" | "--hostname-bin")
                || a.starts_with("--pre=")
                || a.starts_with("--pre-glob=")
                || a.starts_with("--hostname-bin=")
        });
    }
    matches!(
        lower,
        "get-childitem"
            | "gci"
            | "dir"
            | "ls"
            | "get-content"
            | "gc"
            | "cat"
            | "type"
            | "get-location"
            | "gl"
            | "pwd"
            | "select-string"
            | "sls"
            | "get-item"
            | "gi"
            | "get-itemproperty"
            | "gp"
            | "test-path"
            | "resolve-path"
            | "rvpa"
            | "measure-object"
            | "measure"
            | "select-object"
            | "select"
            | "sort-object"
            | "sort"
            | "format-table"
            | "ft"
            | "format-list"
            | "fl"
            | "get-date"
            | "get-process"
            | "gps"
            | "ps"
            | "get-service"
            | "gsv"
            | "get-host"
            | "get-command"
            | "gcm"
            | "get-help"
            | "get-filehash"
            | "rg"
            | "rg.exe"
            | "grep"
            | "head"
            | "tail"
            | "wc"
            | "findstr"
            | "findstr.exe"
            | "where.exe"
    )
}

fn is_safe_ps_null_redirection(node: Node<'_>, src: &[u8]) -> bool {
    let text = node_text(node, src).trim();
    let lower = text.to_ascii_lowercase();
    lower == "2>&1" || lower == "2>$null" || lower == "2> $null" || lower == "2>nul" || lower == "2> nul"
}

fn extract_ps_command_args(node: Node<'_>, src: &[u8]) -> Vec<String> {
    let mut args = Vec::new();
    let mut cursor = node.walk();
    for child in node.children(&mut cursor) {
        if child.kind() == "command_elements" {
            let mut inner = child.walk();
            for elem in child.children(&mut inner) {
                if elem.kind() == "redirection" || elem.kind() == "redirections" {
                    continue;
                }
                let text = unquote_ps_word(node_text(elem, src));
                if !text.is_empty() {
                    args.push(text);
                }
            }
        }
    }
    args
}

fn walk_powershell(node: Node<'_>, src: &[u8], out: &mut Findings, depth: usize) {
    out.visited_nodes += 1;
    if depth >= MAX_AST_DEPTH || out.visited_nodes > MAX_AST_NODES {
        out.depth_exceeded = true;
        return;
    }

    match node.kind() {
        "sub_expression" | "array_expression" => {
            out.has_command_substitution = true;
        }
        "parenthesized_expression" => {
            out.has_unsafe_construct = true;
        }
        "command_invokation_operator" => {
            let op = node_text(node, src).trim();
            out.has_invoke_or_call = true;
            if op == "." {
                out.has_eval_or_source = true;
            }
        }
        "invokation_expression" | "invokation_foreach_expression" => {
            out.has_invoke_or_call = true;
            out.has_unsafe_construct = true;
        }
        "assignment_expression" => {
            out.has_variable_assignment = true;
        }
        "redirection" => {
            if !is_safe_ps_null_redirection(node, src) {
                out.has_redirection = true;
            }
        }
        "file_redirection_operator" => {
            let parent_safe = node
                .parent()
                .is_some_and(|p| is_safe_ps_null_redirection(p, src));
            if !parent_safe {
                out.has_redirection = true;
            }
        }
        "script_block_expression"
        | "function_statement"
        | "class_statement"
        | "for_statement"
        | "foreach_statement"
        | "while_statement"
        | "do_statement"
        | "switch_statement"
        | "if_statement"
        | "try_statement"
        | "trap_statement"
        | "inlinescript_statement"
        | "parallel_statement"
        | "sequence_statement"
        | "data_statement"
        | "expandable_here_string_literal" => {
            out.has_unsafe_construct = true;
        }
        "command" => {
            let mut has_cmd_name = false;
            let mut name_text = String::new();
            let mut dynamic_name = false;
            let mut cursor = node.walk();
            for child in node.children(&mut cursor) {
                match child.kind() {
                    "command_name" | "path_command_name" => {
                        has_cmd_name = true;
                        name_text = unquote_ps_word(node_text(child, src));
                    }
                    "command_name_expr" => {
                        has_cmd_name = true;
                        let raw = node_text(child, src).trim();
                        if raw.starts_with('$') || raw.contains("$(") {
                            dynamic_name = true;
                        }
                        name_text = unquote_ps_word(raw);
                    }
                    "command_invokation_operator" => {
                        out.has_invoke_or_call = true;
                    }
                    _ => {}
                }
            }
            if has_cmd_name && !name_text.is_empty() {
                out.command_count += 1;
                let lower = ps_leaf_lower(&name_text);
                if is_ps_eval_or_source(&lower) {
                    out.has_eval_or_source = true;
                    out.has_invoke_or_call = true;
                }
                if is_ps_write_or_elevation(&lower) {
                    out.has_write_or_elevation = true;
                }
                if lower == "set-variable"
                    || lower == "sv"
                    || lower == "new-variable"
                    || lower == "nv"
                    || lower == "remove-variable"
                    || lower == "rv"
                    || lower == "clear-variable"
                    || lower == "clv"
                {
                    out.has_variable_assignment = true;
                }
                let args = extract_ps_command_args(node, src);
                if dynamic_name || !is_ps_readonly_command(&lower, &args) {
                    out.has_non_readonly_command = true;
                }
                // Check for PowerShell background operator `&` at end of pipeline or Start-Job
                if lower == "start-job" || lower == "sajb" {
                    out.has_background = true;
                }
                out.command_names.insert(name_text);
            } else {
                out.has_non_readonly_command = true;
            }
        }
        "variable" | "braced_variable" => {
            // Check for `$env:X` or variable references inside command position handled above;
            // raw variable expansion inside expandable strings is disallowed for safe_multiline_readonly
            // if it modifies state, handled via assignment_expression.
            let text = node_text(node, src);
            if text.eq_ignore_ascii_case("$env") {
                out.has_unsafe_construct = true;
            }
        }
        _ => {
            // PowerShell 6+ background operator `&` at statement tail
            if node.kind() == "&" {
                let parent_kind = node.parent().map(|p| p.kind()).unwrap_or("");
                if parent_kind == "pipeline" || parent_kind == "statement_list" || parent_kind == "program" {
                    out.has_background = true;
                } else {
                    out.has_invoke_or_call = true;
                }
            }
        }
    }

    let mut cursor = node.walk();
    for child in node.children(&mut cursor) {
        if out.depth_exceeded {
            return;
        }
        walk_powershell(child, src, out, depth + 1);
    }
}

pub fn parse_and_walk_powershell(command: &str) -> Option<(bool, Findings)> {
    let mut parser = Parser::new();
    let lang: tree_sitter::Language = tree_sitter_powershell::LANGUAGE.into();
    if parser.set_language(&lang).is_err() {
        return None;
    }
    let tree = parser.parse(command, None)?;
    let root = tree.root_node();
    let mut findings = Findings::default();
    walk_powershell(root, command.as_bytes(), &mut findings, 0);
    Some((root.has_error(), findings))
}
