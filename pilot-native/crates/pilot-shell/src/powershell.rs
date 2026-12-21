use crate::{
    is_readonly_find_args, is_readonly_git_args, node_text, EnvAssignment, ExtractedCommand,
    ExtractedRedirect, Findings, InspectState, LoopBinding, MAX_AST_DEPTH, MAX_AST_NODES,
};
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

fn is_safe_dotnet_static_type(type_text: &str) -> bool {
    let cleaned = type_text
        .trim()
        .trim_start_matches('[')
        .trim_end_matches(']')
        .trim()
        .to_ascii_lowercase();
    matches!(
        cleaned.as_str(),
        "system.text.utf8encoding"
            | "text.utf8encoding"
            | "system.text.encoding"
            | "text.encoding"
            | "system.math"
            | "math"
            | "system.string"
            | "string"
            | "system.datetime"
            | "datetime"
            | "system.timespan"
            | "timespan"
            | "system.guid"
            | "guid"
            | "system.console"
            | "console"
    )
}

fn ps_node_has_expansion(node: Node<'_>, src: &[u8]) -> bool {
    match node.kind() {
        "variable"
        | "braced_variable"
        | "sub_expression"
        | "array_expression"
        | "expandable_string_literal"
        | "expandable_here_string_literal" => {
            if node.kind() == "expandable_string_literal" {
                let text = node_text(node, src);
                return text.contains('$');
            }
            return true;
        }
        "verbatim_string_literal" | "verbatim_here_string_literal" => return false,
        _ => {}
    }
    let mut cursor = node.walk();
    for child in node.children(&mut cursor) {
        if ps_node_has_expansion(child, src) {
            return true;
        }
    }
    false
}

fn ps_raw_has_unquoted_glob(raw: &str) -> bool {
    let trimmed = raw.trim();
    if trimmed.starts_with('\'') && trimmed.ends_with('\'') && trimmed.len() >= 2 {
        return false;
    }
    if trimmed.starts_with('"') && trimmed.ends_with('"') && trimmed.len() >= 2 {
        return false;
    }
    trimmed.contains('*') || trimmed.contains('?') || trimmed.contains('[')
}

fn classify_ps_redirect(node: Node<'_>, src: &[u8]) -> Option<ExtractedRedirect> {
    let full = node_text(node, src).trim();
    if full.is_empty() {
        return None;
    }
    let mut operator = String::new();
    let mut target_node: Option<Node<'_>> = None;
    let mut cursor = node.walk();
    for child in node.children(&mut cursor) {
        let kind = child.kind();
        if kind == "file_redirection_operator" || kind == "merging_redirection_operator" {
            operator = node_text(child, src).trim().to_string();
        } else if child.is_named() && target_node.is_none() {
            let txt = node_text(child, src).trim();
            if !txt.is_empty() {
                target_node = Some(child);
            }
        }
    }
    let lower_full = full.to_ascii_lowercase();
    if operator.contains(">&") || lower_full.contains(">&1") || lower_full.contains(">&2") {
        return Some(ExtractedRedirect {
            operator: if operator.is_empty() {
                full.to_string()
            } else {
                operator
            },
            target: String::new(),
            dynamic_target: false,
            kind: "fd_dup".to_string(),
            quoted_heredoc: false,
        });
    }
    let (raw_target, dynamic_target) = match target_node {
        Some(tn) => (node_text(tn, src).trim().to_string(), ps_node_has_expansion(tn, src)),
        None => {
            let after = if !operator.is_empty() && full.starts_with(&operator) {
                &full[operator.len()..]
            } else {
                full.trim_start_matches(|c: char| matches!(c, '0'..='6' | '*' | '>' | '<'))
            };
            (after.trim().to_string(), after.contains('$'))
        }
    };
    let unquoted = unquote_ps_word(&raw_target);
    let lower_target = unquoted.to_ascii_lowercase();
    let kind = if lower_target == "$null" || lower_target == "nul" || lower_target == "/dev/null" {
        "null_device"
    } else if operator.starts_with('<') {
        "read"
    } else {
        "write"
    };
    let dynamic_target = if kind == "null_device" {
        false
    } else {
        dynamic_target
    };
    Some(ExtractedRedirect {
        operator: if operator.is_empty() {
            ">".to_string()
        } else {
            operator
        },
        target: unquoted,
        dynamic_target,
        kind: kind.to_string(),
        quoted_heredoc: false,
    })
}

fn parse_inline_ps_redirect_token(raw: &str) -> Option<ExtractedRedirect> {
    let trimmed = raw.trim();
    if trimmed.starts_with('\'') || trimmed.starts_with('"') {
        return None;
    }
    let bytes = trimmed.as_bytes();
    let mut i = 0;
    if i < bytes.len() && (matches!(bytes[i], b'0'..=b'6') || bytes[i] == b'*') {
        i += 1;
    }
    if i >= bytes.len() || bytes[i] != b'>' {
        return None;
    }
    let op_start = 0;
    i += 1;
    if i < bytes.len() && (bytes[i] == b'>' || bytes[i] == b'&') {
        i += 1;
    }
    let op = &trimmed[op_start..i];
    let rest = trimmed[i..].trim();
    if rest.is_empty() {
        return None;
    }
    if op.ends_with('&') && rest.chars().all(|c| c.is_ascii_digit()) {
        return Some(ExtractedRedirect {
            operator: trimmed.to_string(),
            target: String::new(),
            dynamic_target: false,
            kind: "fd_dup".to_string(),
            quoted_heredoc: false,
        });
    }
    let unquoted = unquote_ps_word(rest);
    let lower = unquoted.to_ascii_lowercase();
    let is_null = lower == "$null" || lower == "nul" || lower == "/dev/null";
    let dynamic_target = !is_null && rest.contains('$');
    Some(ExtractedRedirect {
        operator: op.to_string(),
        target: unquoted,
        dynamic_target,
        kind: if is_null { "null_device" } else { "write" }.to_string(),
        quoted_heredoc: false,
    })
}

fn is_ps_builtin_or_cmdlet(lower: &str) -> bool {
    lower.contains('-')
        || matches!(
            lower,
            "cd" | "chdir"
                | "sl"
                | "mkdir"
                | "md"
                | "rmdir"
                | "rd"
                | "del"
                | "erase"
                | "rm"
                | "ri"
                | "cp"
                | "copy"
                | "mv"
                | "move"
                | "ren"
                | "rename"
                | "dir"
                | "ls"
                | "cat"
                | "type"
                | "gc"
                | "echo"
                | "pwd"
                | "gl"
                | "cls"
                | "set"
                | "sv"
                | "nv"
                | "rv"
                | "sal"
                | "iex"
                | "icm"
                | "iwr"
                | "irm"
                | "saps"
                | "sajb"
                | "spps"
                | "sls"
                | "gci"
                | "gi"
                | "gp"
                | "sc"
                | "ac"
                | "ni"
                | "mi"
                | "ci"
                | "rni"
                | "clc"
                | "si"
                | "sp"
                | "rp"
                | "gps"
                | "gsv"
                | "gcm"
                | "ft"
                | "fl"
                | "select"
                | "where"
                | "foreach"
                | "%"
                | "?"
        )
}

fn walk_ps_inspect(
    node: Node<'_>,
    src: &[u8],
    out: &mut InspectState,
    depth: usize,
    in_substitution: bool,
) {
    out.visited_nodes += 1;
    if depth >= MAX_AST_DEPTH || out.visited_nodes > MAX_AST_NODES {
        out.depth_exceeded = true;
        return;
    }

    let mut next_in_sub = in_substitution;
    match node.kind() {
        "comment" => {
            out.has_shell_features = true;
        }
        "sub_expression" | "array_expression" => {
            out.has_command_substitution = true;
            out.has_shell_features = true;
            next_in_sub = true;
        }
        "pipeline" => {
            if node.named_child_count() > 1 {
                out.has_shell_features = true;
            }
        }
        "command_invokation_operator" => {
            out.has_shell_features = true;
            let op = node_text(node, src).trim();
            if op == "." {
                out.has_eval_or_source = true;
            }
        }
        "invokation_expression" | "invokation_foreach_expression" => {
            out.has_shell_features = true;
            let text = node_text(node, src);
            if let Some(colon_pos) = text.find("::") {
                let lhs = &text[..colon_pos];
                if !is_safe_dotnet_static_type(lhs) {
                    out.has_unsafe_dotnet_call = true;
                }
            }
        }
        "assignment_expression" => {
            out.has_shell_features = true;
            let mut lhs_text = String::new();
            let mut rhs_node: Option<Node<'_>> = None;
            let mut cursor = node.walk();
            for child in node.named_children(&mut cursor) {
                if lhs_text.is_empty() {
                    lhs_text = node_text(child, src).trim().to_string();
                } else if rhs_node.is_none() {
                    rhs_node = Some(child);
                }
            }
            if !lhs_text.is_empty() {
                let lower_lhs = lhs_text.to_ascii_lowercase();
                let (scope, var_name) = if let Some(stripped) = lower_lhs.strip_prefix("$env:") {
                    let orig_len = lhs_text.len() - stripped.len();
                    ("powershell_env", lhs_text[orig_len..].to_string())
                } else {
                    ("powershell_var", lhs_text.trim_start_matches('$').to_string())
                };
                let (val, dyn_val) = match rhs_node {
                    Some(rn) => (
                        unquote_ps_word(node_text(rn, src)),
                        ps_node_has_expansion(rn, src),
                    ),
                    None => (String::new(), false),
                };
                out.assignments.push(EnvAssignment {
                    name: var_name,
                    value: val,
                    dynamic_value: dyn_val,
                    scope: scope.to_string(),
                });
            }
        }
        "redirection" => {
            out.has_shell_features = true;
            if let Some(redir) = classify_ps_redirect(node, src) {
                out.redirects.push(redir);
            }
        }
        "foreach_statement" => {
            out.has_control_flow = true;
            out.has_shell_features = true;
            let mut var_name = String::new();
            let mut items = Vec::new();
            let mut has_dynamic_item = false;
            let mut cursor = node.walk();
            for child in node.named_children(&mut cursor) {
                if child.kind() == "variable" && var_name.is_empty() {
                    var_name = node_text(child, src)
                        .trim()
                        .trim_start_matches('$')
                        .to_string();
                } else if child.kind() != "statement_block" && !var_name.is_empty() {
                    if ps_node_has_expansion(child, src) || child.kind() == "pipeline" {
                        has_dynamic_item = true;
                    }
                    let txt = unquote_ps_word(node_text(child, src));
                    if !txt.is_empty() {
                        items.push(txt);
                    }
                }
            }
            if !var_name.is_empty() {
                out.loop_bindings.push(LoopBinding {
                    var_name,
                    items,
                    has_dynamic_item,
                });
            }
        }
        "for_statement"
        | "while_statement"
        | "do_statement"
        | "switch_statement"
        | "if_statement"
        | "try_statement"
        | "trap_statement"
        | "function_statement"
        | "class_statement"
        | "script_block_expression" => {
            out.has_control_flow = true;
            out.has_shell_features = true;
        }
        "command" => {
            let mut has_cmd_name = false;
            let mut raw_name = String::new();
            let mut name_text = String::new();
            let mut dynamic_name = false;
            let mut dot_sourced = false;
            let mut raw_argv = Vec::new();
            let mut argv = Vec::new();
            let mut arg_expansions = Vec::new();
            let mut has_expansion = false;
            let mut cursor = node.walk();
            for child in node.children(&mut cursor) {
                match child.kind() {
                    "command_name" | "path_command_name" => {
                        has_cmd_name = true;
                        raw_name = node_text(child, src).trim().to_string();
                        name_text = unquote_ps_word(&raw_name);
                    }
                    "command_name_expr" => {
                        has_cmd_name = true;
                        raw_name = node_text(child, src).trim().to_string();
                        if ps_node_has_expansion(child, src)
                            || raw_name.starts_with('$')
                            || raw_name.contains("$(")
                        {
                            dynamic_name = true;
                        }
                        name_text = unquote_ps_word(&raw_name);
                    }
                    "command_invokation_operator" => {
                        let op = node_text(child, src).trim();
                        out.has_shell_features = true;
                        if op == "." {
                            dot_sourced = true;
                            out.has_eval_or_source = true;
                        }
                    }
                    "command_elements" => {
                        let mut inner = child.walk();
                        for elem in child.children(&mut inner) {
                            if elem.kind() == "redirection"
                                || elem.kind() == "redirections"
                                || elem.kind() == "command_argument_sep"
                            {
                                continue;
                            }
                            let raw_arg = node_text(elem, src).trim().to_string();
                            if raw_arg.is_empty() {
                                continue;
                            }
                            if elem.kind() == "generic_token" {
                                if let Some(inline_redir) = parse_inline_ps_redirect_token(&raw_arg) {
                                    out.has_shell_features = true;
                                    out.redirects.push(inline_redir);
                                    continue;
                                }
                            }
                            let elem_exp = ps_node_has_expansion(elem, src);
                            if elem_exp || ps_raw_has_unquoted_glob(&raw_arg) {
                                has_expansion = true;
                                out.has_shell_features = true;
                            }
                            argv.push(unquote_ps_word(&raw_arg));
                            raw_argv.push(raw_arg);
                            arg_expansions.push(elem_exp);
                        }
                    }
                    _ => {}
                }
            }
            if has_cmd_name {
                if dynamic_name {
                    out.has_dynamic_command_name = true;
                }
                let lower = ps_leaf_lower(&name_text);
                if is_ps_eval_or_source(&lower) {
                    out.has_eval_or_source = true;
                }
                if lower == "start-job" || lower == "sajb" {
                    out.has_background = true;
                }
                if is_ps_builtin_or_cmdlet(&lower) {
                    out.has_shell_features = true;
                }
                let mut full_argv = Vec::with_capacity(argv.len() + 1);
                full_argv.push(name_text.clone());
                full_argv.extend(argv);
                let mut full_raw = Vec::with_capacity(raw_argv.len() + 1);
                full_raw.push(raw_name);
                full_raw.extend(raw_argv);
                let eval_kind = if is_ps_eval_or_source(&lower) {
                    if lower == "." {
                        "source"
                    } else {
                        "eval"
                    }
                } else if dot_sourced {
                    "source"
                } else {
                    ""
                };
                let mut full_arg_exp = Vec::with_capacity(arg_expansions.len() + 1);
                full_arg_exp.push(dynamic_name);
                full_arg_exp.extend(arg_expansions);
                out.commands.push(ExtractedCommand {
                    name: name_text,
                    dynamic_name,
                    argv: full_argv,
                    raw_argv: full_raw,
                    arg_has_expansion: full_arg_exp,
                    has_expansion,
                    eval_kind: eval_kind.to_string(),
                    subshell_scope: Vec::new(),
                    env_assignments: Vec::new(),
                    heredoc_body: None,
                    heredoc_quoted: false,
                    in_substitution,
                });
            }
        }
        _ => {
            if node.kind() == "&" {
                let parent_kind = node.parent().map(|p| p.kind()).unwrap_or("");
                if parent_kind == "pipeline"
                    || parent_kind == "statement_list"
                    || parent_kind == "program"
                {
                    out.has_background = true;
                }
            }
        }
    }

    let mut cursor = node.walk();
    for child in node.children(&mut cursor) {
        if out.depth_exceeded {
            return;
        }
        walk_ps_inspect(child, src, out, depth + 1, next_in_sub);
    }
}

pub(crate) fn inspect_powershell_into(
    command: &str,
    out: &mut InspectState,
    in_substitution: bool,
) -> Option<bool> {
    let mut parser = Parser::new();
    let lang: tree_sitter::Language = tree_sitter_powershell::LANGUAGE.into();
    if parser.set_language(&lang).is_err() {
        return None;
    }
    let tree = parser.parse(command, None)?;
    let root = tree.root_node();
    walk_ps_inspect(root, command.as_bytes(), out, 0, in_substitution);
    Some(root.has_error())
}
