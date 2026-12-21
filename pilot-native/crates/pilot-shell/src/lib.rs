mod powershell;

use serde::{Deserialize, Serialize};
use std::collections::BTreeSet;
use tree_sitter::{Node, Parser};

pub(crate) const MAX_AST_DEPTH: usize = 256;
pub(crate) const MAX_AST_NODES: usize = 100_000;
const MAX_COMMAND_BYTES: usize = 512 * 1024;
const MAX_RECURSION_DEPTH: usize = 4;

#[derive(Serialize)]
pub struct ShellInspectResponse {
    pub shell: String,
    pub parsed: bool,
    pub depth_exceeded: bool,
    pub has_syntax_error: bool,
    pub has_shell_features: bool,
    pub has_dynamic_command_name: bool,
    pub has_eval_or_source: bool,
    pub has_background: bool,
    pub has_command_substitution: bool,
    pub has_process_substitution: bool,
    pub has_subshell: bool,
    pub has_control_flow: bool,
    pub has_ansi_c_string: bool,
    pub has_unsafe_ansi_c_string: bool,
    pub has_unsafe_dotnet_call: bool,
    pub safe_multiline_readonly: bool,
    pub commands: Vec<ExtractedCommand>,
    pub redirects: Vec<ExtractedRedirect>,
    pub assignments: Vec<EnvAssignment>,
    pub loop_bindings: Vec<LoopBinding>,
}

#[derive(Serialize)]
pub struct ExtractedCommand {
    pub name: String,
    pub dynamic_name: bool,
    pub argv: Vec<String>,
    pub raw_argv: Vec<String>,
    pub arg_has_expansion: Vec<bool>,
    pub has_expansion: bool,
    pub eval_kind: String,
    pub subshell_scope: Vec<u32>,
    pub env_assignments: Vec<EnvAssignment>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub heredoc_body: Option<String>,
    pub heredoc_quoted: bool,
    pub in_substitution: bool,
}

#[derive(Serialize)]
pub struct ExtractedRedirect {
    pub operator: String,
    pub target: String,
    pub dynamic_target: bool,
    pub kind: String,
    pub quoted_heredoc: bool,
}

#[derive(Serialize, Clone)]
pub struct EnvAssignment {
    pub name: String,
    pub value: String,
    pub dynamic_value: bool,
    pub scope: String,
}

#[derive(Serialize)]
pub struct LoopBinding {
    pub var_name: String,
    pub items: Vec<String>,
    pub has_dynamic_item: bool,
}

#[derive(Default)]
pub(crate) struct InspectState {
    pub visited_nodes: usize,
    pub depth_exceeded: bool,
    pub has_syntax_error: bool,
    pub has_shell_features: bool,
    pub has_dynamic_command_name: bool,
    pub has_eval_or_source: bool,
    pub has_background: bool,
    pub has_command_substitution: bool,
    pub has_process_substitution: bool,
    pub has_subshell: bool,
    pub has_control_flow: bool,
    pub has_ansi_c_string: bool,
    pub has_unsafe_ansi_c_string: bool,
    pub has_unsafe_dotnet_call: bool,
    pub commands: Vec<ExtractedCommand>,
    pub redirects: Vec<ExtractedRedirect>,
    pub assignments: Vec<EnvAssignment>,
    pub loop_bindings: Vec<LoopBinding>,
}

#[derive(Deserialize)]
pub struct ShellAnalyzeRequest {
    pub command: String,
    #[serde(default)]
    pub shell: Option<String>,
}

#[derive(Serialize)]
pub struct ShellAnalyzeResponse {
    pub shell: String,
    pub parsed: bool,
    pub depth_exceeded: bool,
    pub has_syntax_error: bool,
    pub has_command_substitution: bool,
    pub has_process_substitution: bool,
    pub has_subshell: bool,
    pub has_ansi_c_string: bool,
    pub has_background: bool,
    pub has_eval_or_source: bool,
    pub has_redirection: bool,
    pub has_variable_assignment: bool,
    pub has_invoke_or_call: bool,
    pub has_write_or_elevation: bool,
    pub safe_multiline_readonly: bool,
    pub command_names: Vec<String>,
}

#[derive(Default)]
pub(crate) struct Findings {
    pub visited_nodes: usize,
    pub depth_exceeded: bool,
    pub has_command_substitution: bool,
    pub has_process_substitution: bool,
    pub has_subshell: bool,
    pub has_ansi_c_string: bool,
    pub has_background: bool,
    pub has_eval_or_source: bool,
    pub has_redirection: bool,
    pub has_variable_assignment: bool,
    pub has_invoke_or_call: bool,
    pub has_write_or_elevation: bool,
    pub has_unsafe_construct: bool,
    pub has_non_readonly_command: bool,
    pub command_count: usize,
    pub command_names: BTreeSet<String>,
}

#[derive(Serialize)]
struct DispatchEnvelope<T: Serialize> {
    ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    data: Option<T>,
    #[serde(skip_serializing_if = "Option::is_none")]
    error: Option<String>,
}

fn envelope_ok<T: Serialize>(value: T) -> String {
    serde_json::to_string(&DispatchEnvelope {
        ok: true,
        data: Some(value),
        error: None,
    })
    .unwrap_or_else(|e| envelope_err(&format!("Serialization error: {e}")))
}

fn envelope_err(msg: &str) -> String {
    serde_json::to_string(&DispatchEnvelope::<()> {
        ok: false,
        data: None,
        error: Some(msg.to_string()),
    })
    .unwrap_or_else(|_| r#"{"ok":false,"error":"internal serialization failure"}"#.to_string())
}

/// Extension dispatcher for Phase-2 PowerShell, safe multiline, and Phase-3 structured AST inspection.
pub fn dispatch_extra(op: &str, req_json: &str) -> Option<String> {
    match op {
        "shell.inspect" => Some(match serde_json::from_str::<ShellAnalyzeRequest>(req_json) {
            Ok(req) => envelope_ok(inspect(&req)),
            Err(e) => envelope_err(&format!("Invalid shell.inspect request: {e}")),
        }),
        "shell.analyze_v2" | "shell.safe_multiline" | "shell.safe_multiline_readonly" => {
            Some(match serde_json::from_str::<ShellAnalyzeRequest>(req_json) {
                Ok(req) => envelope_ok(analyze(&req)),
                Err(e) => envelope_err(&format!("Invalid {op} request: {e}")),
            })
        }
        "shell.analyze_powershell" => {
            Some(match serde_json::from_str::<ShellAnalyzeRequest>(req_json) {
                Ok(mut req) => {
                    req.shell = Some("powershell".to_string());
                    envelope_ok(analyze(&req))
                }
                Err(e) => envelope_err(&format!("Invalid shell.analyze_powershell request: {e}")),
            })
        }
        _ => None,
    }
}

pub(crate) fn node_text<'a>(node: Node<'_>, src: &'a [u8]) -> &'a str {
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

fn is_bash_write_or_elevation(leaf: &str, args: &[String]) -> bool {
    if matches!(
        leaf,
        "sudo"
            | "su"
            | "doas"
            | "pkexec"
            | "rm"
            | "rmdir"
            | "mv"
            | "cp"
            | "dd"
            | "chmod"
            | "chown"
            | "chgrp"
            | "tee"
            | "truncate"
            | "touch"
            | "mkdir"
            | "ln"
            | "install"
            | "mktemp"
            | "kill"
            | "killall"
            | "pkill"
            | "shutdown"
            | "reboot"
            | "curl"
            | "wget"
            | "nc"
            | "ncat"
            | "ssh"
            | "scp"
            | "rsync"
            | "sh"
            | "bash"
            | "zsh"
            | "dash"
            | "fish"
    ) {
        return true;
    }
    if leaf == "sed" && args.iter().any(|a| a == "-i" || a.starts_with("-i")) {
        return true;
    }
    if leaf == "git" {
        return !is_readonly_git_args(args);
    }
    false
}

fn is_safe_readonly_git_config_entry(entry: &str) -> bool {
    let Some((key, _)) = entry.split_once('=') else {
        return false;
    };
    matches!(
        key.trim().to_ascii_lowercase().as_str(),
        "core.quotepath"
            | "core.abbrev"
            | "color.ui"
            | "color.diff"
            | "color.status"
            | "color.branch"
            | "color.log"
            | "color.grep"
            | "i18n.logoutputencoding"
            | "i18n.commitencoding"
            | "advice.detachedhead"
            | "status.showuntrackedfiles"
            | "status.short"
            | "status.branch"
            | "log.date"
            | "log.decorate"
            | "log.abbrevcommit"
            | "diff.algorithm"
            | "diff.noprefix"
            | "diff.renames"
            | "diff.mnemonicprefix"
            | "diff.colormoved"
            | "diff.statgraphwidth"
            | "grep.linenumber"
            | "grep.patterntype"
    )
}

pub(crate) fn is_readonly_git_args(args: &[String]) -> bool {
    let mut i = 0usize;
    while i < args.len() {
        let a = args[i].as_str();
        if a == "-C" {
            // Allow `git -C <dir> <readonly-subcmd>` only when a directory argument follows.
            if i + 1 >= args.len() {
                return false;
            }
            i += 2;
            continue;
        }
        if a == "-c" {
            if i + 1 >= args.len() || !is_safe_readonly_git_config_entry(&args[i + 1]) {
                return false;
            }
            i += 2;
            continue;
        }
        if let Some(attached) = a.strip_prefix("-c") {
            if !attached.is_empty() && is_safe_readonly_git_config_entry(attached) {
                i += 1;
                continue;
            }
            return false;
        }
        if a == "--no-pager" {
            i += 1;
            continue;
        }
        if a.starts_with('-') {
            // Reject unsafe `-c`, `--paginate`, `--exec-path`, `--git-dir`, `--work-tree`, etc.
            return false;
        }
        let sub = a;
        let rest = &args[i + 1..];
        let has_unsafe_output_or_exec_flag = rest.iter().any(|f| {
            matches!(
                f.as_str(),
                "--output" | "--ext-diff" | "--textconv" | "-O" | "--open-files-in-pager"
            ) || f.starts_with("--output=")
                || f.starts_with("--open-files-in-pager=")
                || f.starts_with("-O")
        });
        if has_unsafe_output_or_exec_flag {
            return false;
        }
        return match sub {
            "status" | "log" | "diff" | "show" | "rev-parse" | "ls-files" | "ls-tree"
            | "grep" | "describe" | "shortlog" | "blame" | "rev-list" | "cat-file"
            | "merge-base" | "name-rev" | "for-each-ref" => true,
            "branch" => {
                !rest.iter().any(|f| {
                    matches!(
                        f.as_str(),
                        "-d" | "-D" | "-m" | "-M" | "-c" | "-C" | "-f" | "--delete" | "--move"
                            | "--copy" | "--force" | "--edit-description" | "--set-upstream-to"
                            | "--unset-upstream"
                    ) || f.starts_with("--set-upstream-to=")
                }) && rest
                    .iter()
                    .all(|f| f.starts_with('-'))
            }
            "tag" => rest.iter().all(|f| {
                matches!(f.as_str(), "-l" | "--list" | "-n" | "--sort") || f.starts_with("--sort=")
            }),
            "worktree" => rest.first().is_some_and(|s| s == "list"),
            "config" => rest.iter().any(|f| matches!(f.as_str(), "--get" | "--list" | "-l" | "--get-all"))
                && !rest.iter().any(|f| {
                    matches!(
                        f.as_str(),
                        "--unset" | "--unset-all" | "--add" | "--replace-all" | "--edit" | "-e"
                    )
                }),
            _ => false,
        };
    }
    false
}

pub(crate) fn is_readonly_find_args(args: &[String]) -> bool {
    !args.iter().any(|a| {
        matches!(
            a.as_str(),
            "-exec"
                | "-execdir"
                | "-ok"
                | "-okdir"
                | "-delete"
                | "-fprint"
                | "-fprint0"
                | "-fprintf"
                | "-fls"
        )
    })
}

fn is_bash_readonly_command(leaf: &str, args: &[String]) -> bool {
    match leaf {
        "git" => is_readonly_git_args(args),
        "find" => is_readonly_find_args(args),
        "sort" => !args.iter().any(|a| a == "-o" || a.starts_with("-o") || a.starts_with("--output")),
        "rg" => !args.iter().any(|a| {
            matches!(a.as_str(), "--pre" | "--pre-glob" | "--hostname-bin")
                || a.starts_with("--pre=")
                || a.starts_with("--pre-glob=")
                || a.starts_with("--hostname-bin=")
        }),
        "grep" | "egrep" | "fgrep" | "ls" | "cat" | "head" | "tail" | "wc" | "pwd"
        | "stat" | "file" | "which" | "whereis" | "uname" | "whoami" | "id" | "hostname"
        | "date" | "du" | "df" | "ps" | "tree" | "cut" | "uniq" | "tr" | "nl" | "basename"
        | "dirname" | "realpath" | "readlink" | "md5sum" | "sha256sum" | "shasum" | "cksum"
        | "diff" | "cmp" | "comm" => true,
        _ => false,
    }
}

fn is_safe_bash_redirection(node: Node<'_>, src: &[u8]) -> bool {
    let text = node_text(node, src).trim();
    text == "2>&1"
        || text == "2>/dev/null"
        || text == "2> /dev/null"
        || text.eq_ignore_ascii_case("2>nul")
        || text.eq_ignore_ascii_case("2> nul")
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

fn walk_bash(node: Node<'_>, src: &[u8], out: &mut Findings, depth: usize) {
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
        "file_redirect" => {
            if !is_safe_bash_redirection(node, src) {
                out.has_redirection = true;
            }
        }
        "heredoc_redirect" | "herestring_redirect" => {
            out.has_redirection = true;
            out.has_unsafe_construct = true;
        }
        "variable_assignment" | "declaration_command" | "unset_command" => {
            out.has_variable_assignment = true;
        }
        "expansion" => {
            let text = node_text(node, src);
            if text.contains(":=") || text.contains('=') {
                out.has_variable_assignment = true;
            }
        }
        "for_statement"
        | "c_style_for_statement"
        | "while_statement"
        | "if_statement"
        | "case_statement"
        | "function_definition"
        | "compound_statement"
        | "arithmetic_expansion"
        | "test_command" => {
            out.has_unsafe_construct = true;
        }
        "command" => {
            if let Some(name_node) = node.child_by_field_name("name") {
                let raw_name = node_text(name_node, src);
                let dynamic_name = raw_name.contains('$');
                let normalized = unquote_shell_word(raw_name);
                if !normalized.is_empty() {
                    out.command_count += 1;
                    if is_eval_or_source_name(&normalized) {
                        out.has_eval_or_source = true;
                    }
                    let leaf = normalized.rsplit(['/', '\\']).next().unwrap_or(&normalized);
                    if matches!(leaf, "export" | "unset" | "declare" | "typeset" | "readonly" | "local" | "set") {
                        out.has_variable_assignment = true;
                    }
                    let mut args = Vec::new();
                    let mut arg_cursor = node.walk();
                    for arg_node in node.children_by_field_name("argument", &mut arg_cursor) {
                        args.push(unquote_shell_word(node_text(arg_node, src)));
                    }
                    if is_bash_write_or_elevation(leaf, &args) {
                        out.has_write_or_elevation = true;
                    }
                    if dynamic_name || !is_bash_readonly_command(leaf, &args) {
                        out.has_non_readonly_command = true;
                    }
                    if matches!(leaf, "command" | "builtin") {
                        inspect_command_wrapper(node, src, leaf, out);
                    }
                    if matches!(
                        leaf,
                        "xargs" | "env" | "nohup" | "exec" | "command" | "builtin" | "nice" | "timeout"
                            | "gtimeout" | "time" | "stdbuf"
                    ) {
                        let mut full_argv = Vec::with_capacity(args.len() + 1);
                        full_argv.push(normalized.clone());
                        full_argv.extend(args.iter().cloned());
                        let unwrapped = unwrap_shell_wrapper_argv(&full_argv);
                        if let Some(inner_head) = unwrapped.first() {
                            if unwrapped.len() != full_argv.len() {
                                if is_eval_or_source_name(inner_head) {
                                    out.has_eval_or_source = true;
                                }
                                let inner_leaf = inner_head.rsplit(['/', '\\']).next().unwrap_or(inner_head);
                                let inner_args = &unwrapped[1..];
                                if is_bash_write_or_elevation(inner_leaf, inner_args) {
                                    out.has_write_or_elevation = true;
                                }
                                if !is_bash_readonly_command(inner_leaf, inner_args) {
                                    out.has_non_readonly_command = true;
                                }
                                out.command_names.insert(inner_head.clone());
                            }
                        }
                    }
                    out.command_names.insert(normalized);
                } else {
                    out.has_non_readonly_command = true;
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
        walk_bash(child, src, out, depth + 1);
    }
}

fn unparsed_response(shell: &str) -> ShellAnalyzeResponse {
    ShellAnalyzeResponse {
        shell: shell.to_string(),
        parsed: false,
        depth_exceeded: false,
        has_syntax_error: true,
        has_command_substitution: false,
        has_process_substitution: false,
        has_subshell: false,
        has_ansi_c_string: false,
        has_background: false,
        has_eval_or_source: false,
        has_redirection: false,
        has_variable_assignment: false,
        has_invoke_or_call: false,
        has_write_or_elevation: false,
        safe_multiline_readonly: false,
        command_names: Vec::new(),
    }
}

fn normalize_shell(raw: Option<&str>) -> Option<&'static str> {
    match raw.map(str::trim) {
        None | Some("") => Some("bash"),
        Some(s) if s.eq_ignore_ascii_case("bash") || s.eq_ignore_ascii_case("sh") || s.eq_ignore_ascii_case("zsh") => {
            Some("bash")
        }
        Some(s) if s.eq_ignore_ascii_case("powershell") || s.eq_ignore_ascii_case("pwsh") || s.eq_ignore_ascii_case("ps") => {
            Some("powershell")
        }
        _ => None,
    }
}

fn build_response(shell: &str, has_root_error: bool, findings: Findings) -> ShellAnalyzeResponse {
    let has_syntax_error = has_root_error || findings.depth_exceeded;
    let safe_multiline_readonly = !has_syntax_error
        && !findings.depth_exceeded
        && findings.command_count > 0
        && !findings.has_command_substitution
        && !findings.has_process_substitution
        && !findings.has_subshell
        && !findings.has_ansi_c_string
        && !findings.has_background
        && !findings.has_eval_or_source
        && !findings.has_redirection
        && !findings.has_variable_assignment
        && !findings.has_invoke_or_call
        && !findings.has_write_or_elevation
        && !findings.has_unsafe_construct
        && !findings.has_non_readonly_command;

    ShellAnalyzeResponse {
        shell: shell.to_string(),
        parsed: true,
        depth_exceeded: findings.depth_exceeded,
        has_syntax_error,
        has_command_substitution: findings.has_command_substitution,
        has_process_substitution: findings.has_process_substitution,
        has_subshell: findings.has_subshell,
        has_ansi_c_string: findings.has_ansi_c_string,
        has_background: findings.has_background,
        has_eval_or_source: findings.has_eval_or_source,
        has_redirection: findings.has_redirection,
        has_variable_assignment: findings.has_variable_assignment,
        has_invoke_or_call: findings.has_invoke_or_call,
        has_write_or_elevation: findings.has_write_or_elevation,
        safe_multiline_readonly,
        command_names: findings.command_names.into_iter().collect(),
    }
}

pub fn analyze(req: &ShellAnalyzeRequest) -> ShellAnalyzeResponse {
    let Some(shell) = normalize_shell(req.shell.as_deref()) else {
        return unparsed_response(req.shell.as_deref().unwrap_or("unknown"));
    };
    if req.command.len() > MAX_COMMAND_BYTES || req.command.contains('\0') {
        return unparsed_response(shell);
    }

    if shell == "powershell" {
        let Some((has_error, findings)) = powershell::parse_and_walk_powershell(&req.command) else {
            return unparsed_response(shell);
        };
        return build_response(shell, has_error, findings);
    }

    let mut parser = Parser::new();
    let lang: tree_sitter::Language = tree_sitter_bash::LANGUAGE.into();
    if parser.set_language(&lang).is_err() {
        return unparsed_response(shell);
    }

    let Some(tree) = parser.parse(&req.command, None) else {
        return unparsed_response(shell);
    };

    let root = tree.root_node();
    let mut findings = Findings::default();
    walk_bash(root, req.command.as_bytes(), &mut findings, 0);
    build_response(shell, root.has_error(), findings)
}

fn unparsed_inspect_response(shell: &str) -> ShellInspectResponse {
    ShellInspectResponse {
        shell: shell.to_string(),
        parsed: false,
        depth_exceeded: false,
        has_syntax_error: true,
        has_shell_features: false,
        has_dynamic_command_name: false,
        has_eval_or_source: false,
        has_background: false,
        has_command_substitution: false,
        has_process_substitution: false,
        has_subshell: false,
        has_control_flow: false,
        has_ansi_c_string: false,
        has_unsafe_ansi_c_string: false,
        has_unsafe_dotnet_call: false,
        safe_multiline_readonly: false,
        commands: Vec::new(),
        redirects: Vec::new(),
        assignments: Vec::new(),
        loop_bindings: Vec::new(),
    }
}

/// Returns true iff an ANSI-C string (`$'...'`) decodes purely to whitespace (`^[\t\n\r ]+$`)
/// using only safe whitespace escapes (`\t`, `\n`, `\r`) or literal spaces/tabs/newlines.
fn is_safe_ansi_c_string(raw: &str) -> bool {
    let trimmed = raw.trim();
    if !trimmed.starts_with("$'") || !trimmed.ends_with('\'') || trimmed.len() < 4 {
        return false;
    }
    let inner = &trimmed[2..trimmed.len() - 1];
    let mut chars = inner.chars();
    let mut count = 0usize;
    while let Some(ch) = chars.next() {
        if ch == '\\' {
            match chars.next() {
                Some('t' | 'n' | 'r') => count += 1,
                _ => return false,
            }
        } else if matches!(ch, ' ' | '\t' | '\n' | '\r') {
            count += 1;
        } else {
            return false;
        }
    }
    count > 0
}

fn bash_node_has_expansion(node: Node<'_>, src: &[u8]) -> bool {
    match node.kind() {
        "raw_string" => return false,
        "simple_expansion"
        | "expansion"
        | "command_substitution"
        | "arithmetic_expansion"
        | "process_substitution" => return true,
        _ => {}
    }
    let mut cursor = node.walk();
    for child in node.children(&mut cursor) {
        if bash_node_has_expansion(child, src) {
            return true;
        }
    }
    false
}

fn bash_arg_has_unquoted_shell_feature(node: Node<'_>, src: &[u8], is_start: bool) -> bool {
    match node.kind() {
        "raw_string" => return false,
        "string" => return bash_node_has_expansion(node, src),
        "simple_expansion"
        | "expansion"
        | "command_substitution"
        | "arithmetic_expansion"
        | "process_substitution"
        | "ansi_c_string"
        | "brace_expression" => return true,
        "word" => {
            let txt = node_text(node, src);
            if is_start && txt.starts_with('~') {
                return true;
            }
            return txt.contains('*')
                || txt.contains('?')
                || txt.contains('[')
                || txt.contains('{')
                || txt.contains('\\');
        }
        "concatenation" => {
            let mut cursor = node.walk();
            for (idx, child) in node.children(&mut cursor).enumerate() {
                if bash_arg_has_unquoted_shell_feature(child, src, is_start && idx == 0) {
                    return true;
                }
            }
            return false;
        }
        _ => {
            let mut cursor = node.walk();
            for child in node.children(&mut cursor) {
                if bash_arg_has_unquoted_shell_feature(child, src, is_start) {
                    return true;
                }
            }
            return false;
        }
    }
}

fn is_bash_shell_builtin(leaf: &str) -> bool {
    matches!(
        leaf,
        "cd" | "export"
            | "unset"
            | "source"
            | "."
            | "set"
            | "eval"
            | "exec"
            | "alias"
            | "unalias"
            | "declare"
            | "typeset"
            | "local"
            | "readonly"
            | "shift"
            | "trap"
            | "umask"
            | "ulimit"
            | "pushd"
            | "popd"
            | "dirs"
            | "read"
            | "return"
            | "exit"
            | "break"
            | "continue"
            | "shopt"
            | "hash"
            | "type"
            | "builtin"
            | "command"
            | "jobs"
            | "fg"
            | "bg"
            | "wait"
            | "disown"
            | "history"
            | "fc"
            | "enable"
            | "logout"
            | "times"
    )
}

fn extract_bash_assignment(node: Node<'_>, src: &[u8], scope: &str) -> Option<EnvAssignment> {
    let name_node = node.child_by_field_name("name")?;
    let name = node_text(name_node, src).trim().to_string();
    if name.is_empty() {
        return None;
    }
    let (value, dynamic_value) = match node.child_by_field_name("value") {
        Some(v) => (
            unquote_shell_word(node_text(v, src)),
            bash_node_has_expansion(v, src),
        ),
        None => (String::new(), false),
    };
    Some(EnvAssignment {
        name,
        value,
        dynamic_value,
        scope: scope.to_string(),
    })
}

fn classify_bash_file_redirect(node: Node<'_>, src: &[u8]) -> ExtractedRedirect {
    let full = node_text(node, src).trim();
    let mut operator = String::new();
    let mut fd_prefix = String::new();
    let dest_node = node.child_by_field_name("destination");
    let mut cursor = node.walk();
    for child in node.children(&mut cursor) {
        if child.kind() == "file_descriptor" && fd_prefix.is_empty() {
            fd_prefix = node_text(child, src).trim().to_string();
        } else if !child.is_named() {
            let tok = node_text(child, src).trim();
            if matches!(
                tok,
                ">" | ">>" | ">|" | "<" | "<>" | ">&" | "<&" | "&>" | "&>>"
            ) {
                operator = tok.to_string();
            }
        }
    }
    let full_op = if fd_prefix.is_empty() {
        if operator.is_empty() {
            full.to_string()
        } else {
            operator.clone()
        }
    } else {
        format!("{fd_prefix}{operator}")
    };
    let (raw_target, dynamic_target) = match dest_node {
        Some(d) => (
            node_text(d, src).trim().to_string(),
            bash_node_has_expansion(d, src),
        ),
        None => (String::new(), false),
    };
    let target = unquote_shell_word(&raw_target);
    let is_fd_dup = (operator == ">&" || operator == "<&")
        && !target.is_empty()
        && (target == "-" || target.chars().all(|c| c.is_ascii_digit()));
    let is_null = target == "/dev/null"
        || target.eq_ignore_ascii_case("nul")
        || target.eq_ignore_ascii_case("$null");
    let kind = if is_fd_dup {
        "fd_dup"
    } else if is_null {
        "null_device"
    } else if operator == "<" {
        "read"
    } else {
        "write"
    };
    ExtractedRedirect {
        operator: full_op,
        target,
        dynamic_target: if is_null || is_fd_dup {
            false
        } else {
            dynamic_target
        },
        kind: kind.to_string(),
        quoted_heredoc: false,
    }
}

fn extract_heredoc_info(node: Node<'_>, src: &[u8]) -> (Option<String>, bool, String) {
    let mut op = "<<".to_string();
    let mut quoted = false;
    let mut body: Option<String> = None;
    let mut cursor = node.walk();
    for child in node.children(&mut cursor) {
        match child.kind() {
            "heredoc_start" => {
                let raw = node_text(child, src);
                quoted = raw.contains('\'') || raw.contains('"') || raw.contains('\\');
            }
            "heredoc_body" => {
                body = Some(node_text(child, src).to_string());
            }
            _ if !child.is_named() => {
                let t = node_text(child, src).trim();
                if t == "<<-" || t == "<<" {
                    op = t.to_string();
                }
            }
            _ => {}
        }
    }
    (body, quoted, op)
}

fn skip_xargs_options(argv: &[String]) -> usize {
    let mut i = 1;
    while i < argv.len() {
        let t = argv[i].as_str();
        if t == "--" {
            i += 1;
            break;
        }
        if t.starts_with("--") {
            if matches!(
                t,
                "--max-args"
                    | "--max-procs"
                    | "--max-lines"
                    | "--replace"
                    | "--delimiter"
                    | "--eof"
                    | "--max-chars"
                    | "--arg-file"
                    | "--process-slot-var"
            ) {
                i += 2;
            } else {
                i += 1;
            }
            continue;
        }
        if t.starts_with('-') && t.len() > 1 {
            let bytes = &t.as_bytes()[1..];
            let mut consumes_next = false;
            for (pos, &b) in bytes.iter().enumerate() {
                if matches!(
                    b,
                    b'n' | b'P' | b'L' | b'I' | b'J' | b'd' | b'E' | b's' | b'a' | b'R' | b'S'
                ) {
                    if pos + 1 == bytes.len() {
                        consumes_next = true;
                    }
                    break;
                }
                if b == b'e' {
                    break;
                }
            }
            i += if consumes_next { 2 } else { 1 };
            continue;
        }
        break;
    }
    i
}

fn unwrap_shell_wrapper_argv<'a>(argv: &'a [String]) -> &'a [String] {
    let mut current = argv;
    for _ in 0..8 {
        let Some(head) = current.first() else {
            break;
        };
        let leaf = head
            .rsplit(['/', '\\'])
            .next()
            .unwrap_or(head)
            .to_ascii_lowercase();
        let next_idx = match leaf.as_str() {
            "env" => {
                let mut i = 1;
                while i < current.len() {
                    let t = current[i].as_str();
                    if t == "--" {
                        i += 1;
                        break;
                    }
                    if matches!(t, "-u" | "--unset" | "-C" | "--chdir") {
                        i += 2;
                        continue;
                    }
                    if t.starts_with('-') && t.len() > 1 {
                        i += 1;
                        continue;
                    }
                    if let Some(eq) = t.find('=') {
                        if eq > 0 && t[..eq].chars().all(|c| c.is_ascii_alphanumeric() || c == '_') {
                            i += 1;
                            continue;
                        }
                    }
                    break;
                }
                i
            }
            "nohup" | "exec" | "builtin" => {
                if current.get(1).is_some_and(|s| s == "--") {
                    2
                } else {
                    1
                }
            }
            "xargs" => skip_xargs_options(current),
            "command" => {
                let mut i = 1;
                let mut query_only = false;
                while i < current.len() {
                    let t = current[i].as_str();
                    if t == "--" {
                        i += 1;
                        break;
                    }
                    if t == "-v" || t == "-V" {
                        query_only = true;
                        i += 1;
                        continue;
                    }
                    if t.starts_with('-') && t.len() > 1 {
                        i += 1;
                        continue;
                    }
                    break;
                }
                if query_only {
                    return current;
                }
                i
            }
            "nice" => {
                let mut i = 1;
                while i < current.len() {
                    let t = current[i].as_str();
                    if t == "--" {
                        i += 1;
                        break;
                    }
                    if t == "-n" || t == "--adjustment" {
                        i += 2;
                        continue;
                    }
                    if t.starts_with('-') {
                        i += 1;
                        continue;
                    }
                    break;
                }
                i
            }
            "timeout" | "gtimeout" => {
                let mut i = 1;
                while i < current.len() {
                    let t = current[i].as_str();
                    if t == "--" {
                        i += 1;
                        break;
                    }
                    if matches!(t, "-k" | "--kill-after" | "-s" | "--signal") {
                        i += 2;
                        continue;
                    }
                    if t.starts_with('-') {
                        i += 1;
                        continue;
                    }
                    break;
                }
                if i < current.len() {
                    i += 1;
                }
                i
            }
            "time" | "stdbuf" => {
                let mut i = 1;
                while i < current.len() {
                    let t = current[i].as_str();
                    if t == "--" {
                        i += 1;
                        break;
                    }
                    if leaf == "stdbuf" && matches!(t, "-i" | "-o" | "-e") {
                        i += 2;
                        continue;
                    }
                    if t.starts_with('-') && t.len() > 1 {
                        i += 1;
                        continue;
                    }
                    break;
                }
                i
            }
            _ => return current,
        };
        if next_idx == 0 || next_idx >= current.len() {
            return current;
        }
        current = &current[next_idx..];
    }
    current
}

fn classify_bash_eval_kind(argv: &[String]) -> &'static str {
    let mut saw_exec = false;
    let mut current = argv;
    for _ in 0..8 {
        let Some(head) = current.first() else {
            break;
        };
        let leaf = head
            .rsplit(['/', '\\'])
            .next()
            .unwrap_or(head);
        if leaf == "eval" {
            return "eval";
        }
        if leaf == "source" || leaf == "." {
            return "source";
        }
        if leaf == "exec" {
            saw_exec = true;
        }
        let next = unwrap_shell_wrapper_argv(&current[..]);
        if std::ptr::eq(next.as_ptr(), current.as_ptr()) && next.len() == current.len() {
            break;
        }
        current = next;
    }
    if let Some(head) = current.first() {
        let leaf = head.rsplit(['/', '\\']).next().unwrap_or(head);
        if leaf == "eval" {
            return "eval";
        }
        if leaf == "source" || leaf == "." {
            return "source";
        }
    }
    if saw_exec {
        "exec"
    } else {
        ""
    }
}

fn is_posix_merged_c_flag(flag: &str) -> bool {
    flag.len() >= 2
        && flag.starts_with('-')
        && !flag.starts_with("--")
        && flag[1..].bytes().all(|b| b.is_ascii_lowercase())
        && flag[1..].contains('c')
}

fn is_ps_command_flag(lower: &str) -> bool {
    lower.len() >= 2 && "-command".starts_with(lower)
}

fn is_ps_encoded_command_flag(lower: &str) -> bool {
    lower == "-ec" || (lower.len() >= 2 && "-encodedcommand".starts_with(lower))
}

fn decode_base64_utf16le(encoded: &str) -> Option<String> {
    let cleaned: Vec<u8> = encoded
        .bytes()
        .filter(|b| !b.is_ascii_whitespace())
        .collect();
    if cleaned.is_empty() || cleaned.len() % 4 != 0 {
        return None;
    }
    let mut bytes = Vec::with_capacity((cleaned.len() / 4) * 3);
    for chunk in cleaned.chunks_exact(4) {
        let v0 = b64_val(chunk[0])?;
        let v1 = b64_val(chunk[1])?;
        let pad2 = chunk[2] == b'=';
        let pad3 = chunk[3] == b'=';
        if pad2 && !pad3 {
            return None;
        }
        let v2 = if pad2 { 0 } else { b64_val(chunk[2])? };
        let v3 = if pad3 { 0 } else { b64_val(chunk[3])? };
        bytes.push((v0 << 2) | (v1 >> 4));
        if !pad2 {
            bytes.push((v1 << 4) | (v2 >> 2));
        }
        if !pad3 {
            bytes.push((v2 << 6) | v3);
        }
    }
    if bytes.is_empty() || bytes.len() % 2 != 0 {
        return None;
    }
    let u16s: Vec<u16> = bytes
        .chunks_exact(2)
        .map(|pair| u16::from_le_bytes([pair[0], pair[1]]))
        .collect();
    let decoded = String::from_utf16(&u16s).ok()?;
    if decoded.contains('\0') {
        return None;
    }
    Some(decoded)
}

fn b64_val(b: u8) -> Option<u8> {
    match b {
        b'A'..=b'Z' => Some(b - b'A'),
        b'a'..=b'z' => Some(b - b'a' + 26),
        b'0'..=b'9' => Some(b - b'0' + 52),
        b'+' => Some(62),
        b'/' => Some(63),
        _ => None,
    }
}

enum InlineShellExtract {
    Script(&'static str, String),
    InvalidEncoded,
}

fn extract_inline_shell_script(argv: &[String]) -> Option<InlineShellExtract> {
    let effective = unwrap_shell_wrapper_argv(argv);
    let head = effective.first()?;
    let leaf = head
        .rsplit(['/', '\\'])
        .next()
        .unwrap_or(head)
        .to_ascii_lowercase();
    let bare = leaf
        .strip_suffix(".exe")
        .or_else(|| leaf.strip_suffix(".cmd"))
        .or_else(|| leaf.strip_suffix(".bat"))
        .unwrap_or(&leaf);

    if matches!(bare, "sh" | "bash" | "zsh" | "dash" | "fish") {
        let mut i = 1;
        let mut saw_c = false;
        while i < effective.len() {
            let f = effective[i].as_str();
            if f == "--" {
                i += 1;
                break;
            }
            if f == "-o" || f == "+o" {
                i += 2;
                continue;
            }
            if f == "-c" || is_posix_merged_c_flag(f) {
                saw_c = true;
                i += 1;
                continue;
            }
            if f.starts_with('-') || f.starts_with('+') {
                i += 1;
                continue;
            }
            break;
        }
        if saw_c && i < effective.len() {
            return Some(InlineShellExtract::Script("bash", effective[i].clone()));
        }
        return None;
    }
    if matches!(bare, "powershell" | "pwsh") {
        let mut i = 1;
        while i < effective.len() {
            let f = effective[i].to_ascii_lowercase();
            if is_ps_command_flag(&f) {
                return effective
                    .get(i + 1)
                    .map(|s| InlineShellExtract::Script("powershell", s.clone()));
            }
            if is_ps_encoded_command_flag(&f) {
                return match effective.get(i + 1).and_then(|s| decode_base64_utf16le(s)) {
                    Some(decoded) => Some(InlineShellExtract::Script("powershell", decoded)),
                    None => Some(InlineShellExtract::InvalidEncoded),
                };
            }
            i += 1;
        }
    }
    None
}

fn is_posix_shell_name(argv: &[String]) -> bool {
    let effective = unwrap_shell_wrapper_argv(argv);
    let Some(head) = effective.first() else {
        return false;
    };
    let leaf = head
        .rsplit(['/', '\\'])
        .next()
        .unwrap_or(head)
        .to_ascii_lowercase();
    matches!(leaf.as_str(), "sh" | "bash" | "zsh" | "dash")
}

struct PendingHeredoc {
    body: Option<String>,
    quoted: bool,
}

fn inspect_bash_wrapper_eval(node: Node<'_>, src: &[u8], wrapper: &str, out: &mut InspectState) {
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
        break;
    }
}

fn walk_bash_inspect(
    node: Node<'_>,
    src: &[u8],
    out: &mut InspectState,
    depth: usize,
    recursion_depth: usize,
    in_substitution: bool,
    scope_stack: &mut Vec<u32>,
    next_scope_id: &mut u32,
    pending_heredoc: Option<PendingHeredoc>,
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
        "command_substitution" => {
            out.has_command_substitution = true;
            out.has_shell_features = true;
            next_in_sub = true;
        }
        "process_substitution" => {
            out.has_process_substitution = true;
            out.has_shell_features = true;
            next_in_sub = true;
        }
        "subshell" => {
            out.has_subshell = true;
            out.has_shell_features = true;
            *next_scope_id += 1;
            scope_stack.push(*next_scope_id);
            let mut cursor = node.walk();
            for child in node.children(&mut cursor) {
                if out.depth_exceeded {
                    break;
                }
                walk_bash_inspect(
                    child,
                    src,
                    out,
                    depth + 1,
                    recursion_depth,
                    next_in_sub,
                    scope_stack,
                    next_scope_id,
                    None,
                );
            }
            scope_stack.pop();
            return;
        }
        "ansi_c_string" => {
            out.has_ansi_c_string = true;
            out.has_shell_features = true;
            if !is_safe_ansi_c_string(node_text(node, src)) {
                out.has_unsafe_ansi_c_string = true;
            }
        }
        "simple_expansion" | "expansion" | "arithmetic_expansion" | "brace_expression" => {
            out.has_shell_features = true;
        }
        "for_statement" => {
            out.has_control_flow = true;
            out.has_shell_features = true;
            let var_name = node
                .child_by_field_name("variable")
                .map(|v| node_text(v, src).trim().to_string())
                .unwrap_or_default();
            let mut items = Vec::new();
            let mut has_dynamic_item = false;
            let mut cursor = node.walk();
            for val in node.children_by_field_name("value", &mut cursor) {
                if bash_node_has_expansion(val, src) {
                    has_dynamic_item = true;
                }
                items.push(unquote_shell_word(node_text(val, src)));
            }
            if items.is_empty() {
                has_dynamic_item = true;
            }
            if !var_name.is_empty() {
                out.loop_bindings.push(LoopBinding {
                    var_name,
                    items,
                    has_dynamic_item,
                });
            }
        }
        "c_style_for_statement"
        | "while_statement"
        | "if_statement"
        | "case_statement"
        | "function_definition"
        | "compound_statement"
        | "test_command" => {
            out.has_control_flow = true;
            out.has_shell_features = true;
        }
        "redirected_statement" => {
            out.has_shell_features = true;
            let mut attached: Option<PendingHeredoc> = pending_heredoc;
            let mut cursor = node.walk();
            for child in node.children(&mut cursor) {
                if child.kind() == "heredoc_redirect" && attached.is_none() {
                    let (body, quoted, _) = extract_heredoc_info(child, src);
                    attached = Some(PendingHeredoc { body, quoted });
                }
            }
            let body_id = node.child_by_field_name("body").map(|n| n.id());
            let mut c2 = node.walk();
            for child in node.children(&mut c2) {
                if out.depth_exceeded {
                    return;
                }
                if Some(child.id()) == body_id {
                    walk_bash_inspect(
                        child,
                        src,
                        out,
                        depth + 1,
                        recursion_depth,
                        next_in_sub,
                        scope_stack,
                        next_scope_id,
                        attached.take(),
                    );
                } else {
                    walk_bash_inspect(
                        child,
                        src,
                        out,
                        depth + 1,
                        recursion_depth,
                        next_in_sub,
                        scope_stack,
                        next_scope_id,
                        None,
                    );
                }
            }
            return;
        }
        "file_redirect" => {
            out.has_shell_features = true;
            out.redirects.push(classify_bash_file_redirect(node, src));
        }
        "heredoc_redirect" => {
            out.has_shell_features = true;
            let (_, quoted, op) = extract_heredoc_info(node, src);
            out.redirects.push(ExtractedRedirect {
                operator: op,
                target: String::new(),
                dynamic_target: false,
                kind: "heredoc".to_string(),
                quoted_heredoc: quoted,
            });
        }
        "herestring_redirect" => {
            out.has_shell_features = true;
            let mut cursor = node.walk();
            let mut target = String::new();
            let mut dyn_target = false;
            for child in node.named_children(&mut cursor) {
                target = unquote_shell_word(node_text(child, src));
                dyn_target = bash_node_has_expansion(child, src);
                break;
            }
            out.redirects.push(ExtractedRedirect {
                operator: "<<<".to_string(),
                target,
                dynamic_target: dyn_target,
                kind: "herestring".to_string(),
                quoted_heredoc: false,
            });
        }
        "declaration_command" => {
            out.has_shell_features = true;
            let raw_decl = node_text(node, src).trim_start();
            let scope = if raw_decl.starts_with("export") {
                "export"
            } else {
                "declare"
            };
            let mut cursor = node.walk();
            for child in node.children(&mut cursor) {
                if out.depth_exceeded {
                    return;
                }
                if child.kind() == "variable_assignment" {
                    if let Some(assign) = extract_bash_assignment(child, src, scope) {
                        out.assignments.push(assign);
                    }
                    if let Some(val) = child.child_by_field_name("value") {
                        walk_bash_inspect(
                            val,
                            src,
                            out,
                            depth + 1,
                            recursion_depth,
                            next_in_sub,
                            scope_stack,
                            next_scope_id,
                            None,
                        );
                    }
                } else {
                    walk_bash_inspect(
                        child,
                        src,
                        out,
                        depth + 1,
                        recursion_depth,
                        next_in_sub,
                        scope_stack,
                        next_scope_id,
                        None,
                    );
                }
            }
            return;
        }
        "unset_command" => {
            out.has_shell_features = true;
            let mut cursor = node.walk();
            for child in node.named_children(&mut cursor) {
                let name = unquote_shell_word(node_text(child, src));
                if !name.is_empty() && !name.starts_with('-') {
                    out.assignments.push(EnvAssignment {
                        name,
                        value: String::new(),
                        dynamic_value: false,
                        scope: "unset".to_string(),
                    });
                }
            }
        }
        "variable_assignment" => {
            out.has_shell_features = true;
            if let Some(assign) = extract_bash_assignment(node, src, "standalone") {
                out.assignments.push(assign);
            }
            if let Some(val) = node.child_by_field_name("value") {
                walk_bash_inspect(
                    val,
                    src,
                    out,
                    depth + 1,
                    recursion_depth,
                    next_in_sub,
                    scope_stack,
                    next_scope_id,
                    None,
                );
            }
            return;
        }
        "command" => {
            let mut prefix_env = Vec::new();
            let mut direct_heredoc = pending_heredoc;
            let mut child_cursor = node.walk();
            for child in node.children(&mut child_cursor) {
                if child.kind() == "variable_assignment" {
                    if let Some(assign) = extract_bash_assignment(child, src, "prefix") {
                        if assign.dynamic_value {
                            out.has_shell_features = true;
                        }
                        out.assignments.push(assign.clone());
                        prefix_env.push(assign);
                    }
                } else if child.kind() == "heredoc_redirect" && direct_heredoc.is_none() {
                    let (body, quoted, _) = extract_heredoc_info(child, src);
                    direct_heredoc = Some(PendingHeredoc { body, quoted });
                }
            }

            let mut recursive_scripts: Vec<(&'static str, String)> = Vec::new();
            if let Some(name_node) = node.child_by_field_name("name") {
                let raw_name = node_text(name_node, src).trim().to_string();
                let dynamic_name = bash_node_has_expansion(name_node, src);
                let normalized = unquote_shell_word(&raw_name);
                if dynamic_name {
                    out.has_dynamic_command_name = true;
                    out.has_shell_features = true;
                }
                let leaf = normalized.rsplit(['/', '\\']).next().unwrap_or(&normalized);
                if is_eval_or_source_name(&normalized) {
                    out.has_eval_or_source = true;
                }
                if is_bash_shell_builtin(leaf) {
                    out.has_shell_features = true;
                }
                if matches!(leaf, "command" | "builtin") {
                    inspect_bash_wrapper_eval(node, src, leaf, out);
                }

                let mut argv = vec![normalized.clone()];
                let mut raw_argv = vec![raw_name];
                let mut arg_has_expansion = vec![dynamic_name];
                let mut has_expansion = dynamic_name;
                let mut arg_cursor = node.walk();
                for arg_node in node.children_by_field_name("argument", &mut arg_cursor) {
                    let raw_arg = node_text(arg_node, src).trim().to_string();
                    let arg_exp = bash_node_has_expansion(arg_node, src);
                    if bash_arg_has_unquoted_shell_feature(arg_node, src, true) {
                        has_expansion = true;
                        out.has_shell_features = true;
                    }
                    argv.push(unquote_shell_word(&raw_arg));
                    raw_argv.push(raw_arg);
                    arg_has_expansion.push(arg_exp);
                }

                let (heredoc_body, heredoc_quoted) = match direct_heredoc {
                    Some(hd) => (hd.body, hd.quoted),
                    None => (None, false),
                };

                let eval_kind = classify_bash_eval_kind(&argv);
                if !eval_kind.is_empty() {
                    out.has_eval_or_source = true;
                }

                match extract_inline_shell_script(&argv) {
                    Some(InlineShellExtract::Script(dialect, script)) => {
                        recursive_scripts.push((dialect, script));
                    }
                    Some(InlineShellExtract::InvalidEncoded) => {
                        out.has_syntax_error = true;
                    }
                    None => {}
                }
                if let Some(ref body) = heredoc_body {
                    if !body.trim().is_empty() && is_posix_shell_name(&argv) {
                        recursive_scripts.push(("bash", body.clone()));
                    }
                }

                out.commands.push(ExtractedCommand {
                    name: normalized,
                    dynamic_name,
                    argv,
                    raw_argv,
                    arg_has_expansion,
                    has_expansion,
                    eval_kind: eval_kind.to_string(),
                    subshell_scope: scope_stack.clone(),
                    env_assignments: prefix_env,
                    heredoc_body,
                    heredoc_quoted,
                    in_substitution,
                });
            }

            // Recurse into child expressions (command substitutions, redirects, prefix RHS, etc.)
            // without re-processing direct variable_assignments as standalone.
            let mut walk_cursor = node.walk();
            for child in node.children(&mut walk_cursor) {
                if out.depth_exceeded {
                    return;
                }
                if child.kind() == "variable_assignment" {
                    if let Some(val) = child.child_by_field_name("value") {
                        walk_bash_inspect(
                            val,
                            src,
                            out,
                            depth + 1,
                            recursion_depth,
                            next_in_sub,
                            scope_stack,
                            next_scope_id,
                            None,
                        );
                    }
                } else {
                    walk_bash_inspect(
                        child,
                        src,
                        out,
                        depth + 1,
                        recursion_depth,
                        next_in_sub,
                        scope_stack,
                        next_scope_id,
                        None,
                    );
                }
            }

            // Recursively inspect inline `sh/bash/zsh/dash -c` scripts and shell heredoc bodies.
            for (dialect, script) in recursive_scripts {
                if recursion_depth >= MAX_RECURSION_DEPTH {
                    out.depth_exceeded = true;
                    return;
                }
                if script.len() > MAX_COMMAND_BYTES || script.contains('\0') {
                    out.has_syntax_error = true;
                    return;
                }
                let prev_features = out.has_shell_features;
                if dialect == "powershell" {
                    match powershell::inspect_powershell_into(&script, out, in_substitution) {
                        Some(has_err) => {
                            if has_err {
                                out.has_syntax_error = true;
                            }
                        }
                        None => out.has_syntax_error = true,
                    }
                } else {
                    *next_scope_id += 1;
                    scope_stack.push(*next_scope_id);
                    inspect_bash_script(&script, out, recursion_depth + 1, in_substitution, scope_stack, next_scope_id);
                    scope_stack.pop();
                }
                // Preserve outer has_shell_features unless the inner script itself triggered hazards.
                out.has_shell_features = prev_features;
            }
            return;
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
                    out.has_shell_features = true;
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
        walk_bash_inspect(
            child,
            src,
            out,
            depth + 1,
            recursion_depth,
            next_in_sub,
            scope_stack,
            next_scope_id,
            None,
        );
    }
}

fn inspect_bash_script(
    script: &str,
    out: &mut InspectState,
    recursion_depth: usize,
    in_substitution: bool,
    scope_stack: &mut Vec<u32>,
    next_scope_id: &mut u32,
) -> bool {
    let mut parser = Parser::new();
    let lang: tree_sitter::Language = tree_sitter_bash::LANGUAGE.into();
    if parser.set_language(&lang).is_err() {
        out.has_syntax_error = true;
        return false;
    }
    let Some(tree) = parser.parse(script, None) else {
        out.has_syntax_error = true;
        return false;
    };
    let root = tree.root_node();
    if root.has_error() {
        out.has_syntax_error = true;
    }
    walk_bash_inspect(
        root,
        script.as_bytes(),
        out,
        0,
        recursion_depth,
        in_substitution,
        scope_stack,
        next_scope_id,
        None,
    );
    true
}

pub fn inspect(req: &ShellAnalyzeRequest) -> ShellInspectResponse {
    let Some(shell) = normalize_shell(req.shell.as_deref()) else {
        return unparsed_inspect_response(req.shell.as_deref().unwrap_or("unknown"));
    };
    if req.command.len() > MAX_COMMAND_BYTES || req.command.contains('\0') {
        return unparsed_inspect_response(shell);
    }

    let mut state = InspectState::default();
    let mut scope_stack = Vec::new();
    let mut next_scope_id = 0u32;
    let parsed = if shell == "powershell" {
        match powershell::inspect_powershell_into(&req.command, &mut state, false) {
            Some(has_err) => {
                if has_err {
                    state.has_syntax_error = true;
                }
                true
            }
            None => false,
        }
    } else {
        inspect_bash_script(
            &req.command,
            &mut state,
            0,
            false,
            &mut scope_stack,
            &mut next_scope_id,
        )
    };

    if !parsed {
        return unparsed_inspect_response(shell);
    }

    // Recursively inspect inline bash/powershell scripts invoked from PowerShell as well.
    if shell == "powershell" {
        let mut nested: Vec<(&'static str, String, bool)> = Vec::new();
        for cmd in &state.commands {
            match extract_inline_shell_script(&cmd.argv) {
                Some(InlineShellExtract::Script(dialect, script)) => {
                    nested.push((dialect, script, cmd.in_substitution));
                }
                Some(InlineShellExtract::InvalidEncoded) => {
                    state.has_syntax_error = true;
                }
                None => {}
            }
        }
        let prev_features = state.has_shell_features;
        for (dialect, script, in_sub) in nested {
            if script.len() > MAX_COMMAND_BYTES || script.contains('\0') {
                state.has_syntax_error = true;
                break;
            }
            if dialect == "bash" {
                next_scope_id += 1;
                scope_stack.push(next_scope_id);
                inspect_bash_script(&script, &mut state, 1, in_sub, &mut scope_stack, &mut next_scope_id);
                scope_stack.pop();
            } else if let Some(has_err) = powershell::inspect_powershell_into(&script, &mut state, in_sub) {
                if has_err {
                    state.has_syntax_error = true;
                }
            }
        }
        state.has_shell_features = prev_features;
    }

    if state.commands.len() != 1
        || !state.redirects.is_empty()
        || state.has_command_substitution
        || state.has_process_substitution
        || state.has_subshell
        || state.has_control_flow
        || state.has_ansi_c_string
        || state.has_background
    {
        state.has_shell_features = true;
    }

    let has_syntax_error = state.has_syntax_error || state.depth_exceeded;
    let safe_multiline_readonly = analyze(req).safe_multiline_readonly;

    ShellInspectResponse {
        shell: shell.to_string(),
        parsed: true,
        depth_exceeded: state.depth_exceeded,
        has_syntax_error,
        has_shell_features: state.has_shell_features,
        has_dynamic_command_name: state.has_dynamic_command_name,
        has_eval_or_source: state.has_eval_or_source,
        has_background: state.has_background,
        has_command_substitution: state.has_command_substitution,
        has_process_substitution: state.has_process_substitution,
        has_subshell: state.has_subshell,
        has_control_flow: state.has_control_flow,
        has_ansi_c_string: state.has_ansi_c_string,
        has_unsafe_ansi_c_string: state.has_unsafe_ansi_c_string,
        has_unsafe_dotnet_call: state.has_unsafe_dotnet_call,
        safe_multiline_readonly,
        commands: state.commands,
        redirects: state.redirects,
        assignments: state.assignments,
        loop_bindings: state.loop_bindings,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn bash_req(command: &str) -> ShellAnalyzeRequest {
        ShellAnalyzeRequest {
            command: command.to_string(),
            shell: None,
        }
    }

    fn ps_req(command: &str) -> ShellAnalyzeRequest {
        ShellAnalyzeRequest {
            command: command.to_string(),
            shell: Some("powershell".to_string()),
        }
    }

    #[test]
    fn detects_hidden_substitutions_ansi_c_and_eval_in_bash_ast() {
        let sub = analyze(&bash_req(r#"echo "prefix $(id) suffix""#));
        assert!(sub.parsed);
        assert!(sub.has_command_substitution);
        assert!(sub.command_names.iter().any(|c| c == "id"));

        let ansi = analyze(&bash_req(r#"echo $'hello\nrm -rf /'"#));
        assert!(ansi.has_ansi_c_string);

        let proc_sub = analyze(&bash_req("diff <(ls a) <(ls b)"));
        assert!(proc_sub.has_process_substitution);

        let safe = analyze(&bash_req("git status -s && rg -n 'TODO' src/"));
        assert!(safe.parsed);
        assert!(!safe.has_command_substitution);
        assert!(!safe.has_process_substitution);
        assert!(!safe.has_ansi_c_string);
        assert!(!safe.has_background);
        assert!(!safe.has_eval_or_source);
        assert!(safe.safe_multiline_readonly);
        assert!(safe.command_names.iter().any(|c| c == "git"));
        assert!(safe.command_names.iter().any(|c| c == "rg"));
    }

    #[test]
    fn ignores_substitutions_inside_single_quotes() {
        let quoted = analyze(&bash_req("echo '$(whoami)'"));
        assert!(quoted.parsed);
        assert!(!quoted.has_command_substitution);
    }

    #[test]
    fn flags_depth_exceeded_fail_closed_on_deeply_nested_shell_ast() {
        let deep = format!("{}echo $'hi'{}", "(".repeat(280), ")".repeat(280));
        let res = analyze(&bash_req(&deep));
        assert!(res.depth_exceeded);
        assert!(res.has_syntax_error);
        assert!(!res.safe_multiline_readonly);
    }

    #[test]
    fn catches_backticks_heredoc_obfuscated_eval_exec_source_and_compound_background() {
        let bt = analyze(&bash_req(r#"echo "hello `whoami`""#));
        assert!(bt.parsed);
        assert!(bt.has_command_substitution);
        assert!(bt.command_names.iter().any(|c| c == "whoami"));

        let unquoted_hd = analyze(&bash_req("cat <<EOF\n$(id)\nEOF\n"));
        assert!(unquoted_hd.has_command_substitution);

        let quoted_hd = analyze(&bash_req("cat <<'EOF'\n$(id)\nEOF\n"));
        assert!(!quoted_hd.has_command_substitution);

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
            let res = analyze(&bash_req(cmd));
            assert!(res.has_eval_or_source, "expected eval/source flag for: {cmd}");
        }

        let lookup = analyze(&bash_req("command -v eval"));
        assert!(!lookup.has_eval_or_source);

        let bg = analyze(&bash_req("{ sleep 5 & }"));
        assert!(bg.has_background);

        let redir = analyze(&bash_req("ls /tmp 2>&1"));
        assert!(!redir.has_background);
        assert!(!redir.has_redirection);

        let nul = analyze(&bash_req("echo hi\0rm -rf /"));
        assert!(!nul.parsed);
        assert!(nul.has_syntax_error);
    }

    #[test]
    fn analyzes_powershell_dangerous_constructs_and_obfuscation() {
        let iex = analyze(&ps_req("Invoke-Expression $payload"));
        assert_eq!(iex.shell, "powershell");
        assert!(iex.parsed);
        assert!(iex.has_eval_or_source);
        assert!(iex.has_invoke_or_call);
        assert!(!iex.safe_multiline_readonly);

        // Backtick-obfuscated iex
        let obf = analyze(&ps_req("I`Ex 'whoami'"));
        assert!(obf.parsed);
        assert!(obf.has_eval_or_source);

        let sp = analyze(&ps_req("Start-Process powershell -Verb RunAs"));
        assert!(sp.parsed);
        assert!(sp.has_write_or_elevation);
        assert!(!sp.safe_multiline_readonly);

        let sub = analyze(&ps_req("Get-ChildItem $(whoami)"));
        assert!(sub.parsed);
        assert!(sub.has_command_substitution);
        assert!(!sub.safe_multiline_readonly);

        let call_op = analyze(&ps_req("& 'C:\\Windows\\System32\\cmd.exe' /c dir"));
        assert!(call_op.parsed);
        assert!(call_op.has_invoke_or_call);
        assert!(!call_op.safe_multiline_readonly);

        let redir = analyze(&ps_req("Get-ChildItem > out.txt"));
        assert!(redir.parsed);
        assert!(redir.has_redirection);
        assert!(!redir.safe_multiline_readonly);

        let append = analyze(&ps_req("Get-Content a.txt >> out.txt"));
        assert!(append.parsed);
        assert!(append.has_redirection);

        let write_cmd = analyze(&ps_req("Set-Content -Path a.txt -Value 'hack'"));
        assert!(write_cmd.parsed);
        assert!(write_cmd.has_write_or_elevation);
        assert!(!write_cmd.safe_multiline_readonly);

        let rm_cmd = analyze(&ps_req("Remove-Item -Recurse -Force C:\\temp"));
        assert!(rm_cmd.parsed);
        assert!(rm_cmd.has_write_or_elevation);
        assert!(!rm_cmd.safe_multiline_readonly);

        let assign = analyze(&ps_req("$env:PATH = 'C:\\evil'"));
        assert!(assign.parsed);
        assert!(assign.has_variable_assignment);
        assert!(!assign.safe_multiline_readonly);

        // PowerShell array subexpression @(...) command substitution & .NET static invocation
        let arr_sub = analyze(&ps_req("Get-ChildItem @(whoami)"));
        assert!(arr_sub.parsed);
        assert!(arr_sub.has_command_substitution);
        assert!(!arr_sub.safe_multiline_readonly);

        let arr_multi = analyze(&ps_req("Get-Location\nGet-ChildItem @(Get-Location)"));
        assert!(arr_multi.parsed);
        assert!(arr_multi.has_command_substitution);
        assert!(!arr_multi.safe_multiline_readonly);

        let dotnet_write = analyze(&ps_req("[System.IO.File]::WriteAllText('a','b')"));
        assert!(dotnet_write.parsed);
        assert!(dotnet_write.has_invoke_or_call);
        assert!(!dotnet_write.safe_multiline_readonly);

        let dotnet_proc = analyze(&ps_req("Get-Location\n[System.Diagnostics.Process]::Start('calc')"));
        assert!(dotnet_proc.parsed);
        assert!(dotnet_proc.has_invoke_or_call);
        assert!(!dotnet_proc.safe_multiline_readonly);

        let ps_sort_out = analyze(&ps_req("Get-Location\nsort -o leak.txt a.txt"));
        assert!(!ps_sort_out.safe_multiline_readonly);

        let ps_rg_host = analyze(&ps_req("Get-Location\nrg --hostname-bin=evil pattern"));
        assert!(!ps_rg_host.safe_multiline_readonly);

        // PowerShell DoS depth cap fail-closed
        let deep_ps = format!("{}Get-Location{}", "(".repeat(280), ")".repeat(280));
        let deep_res = analyze(&ps_req(&deep_ps));
        assert!(deep_res.depth_exceeded);
        assert!(deep_res.has_syntax_error);
        assert!(!deep_res.safe_multiline_readonly);
    }

    #[test]
    fn validates_safe_multiline_readonly_for_bash_and_powershell_fail_closed() {
        // Safe multiline readonly Bash script -> allowed
        let bash_safe = analyze(&bash_req(
            "# Inspect workspace state\ngit status -s\ngit log -n 5 --oneline\nrg -n 'TODO' src/\n",
        ));
        assert!(bash_safe.parsed);
        assert!(!bash_safe.has_syntax_error);
        assert!(bash_safe.safe_multiline_readonly);

        // Safe multiline readonly PowerShell script -> allowed
        let ps_safe = analyze(&ps_req(
            "Get-Location\nGet-ChildItem src\ngit status -s\n",
        ));
        assert!(ps_safe.parsed);
        assert!(!ps_safe.has_syntax_error);
        assert!(ps_safe.safe_multiline_readonly);

        // Unsafe multiline scripts MUST be denied fail-closed
        for bad_bash in [
            "git status\nrm -rf target",
            "git status\ngit commit -m hi",
            "git status\nFOO=bar ls",
            "git status > out.txt\nls",
            "git status\n$(whoami)",
            "git status\nsudo ls",
            "git status\nfind . -exec rm {} \\;",
            "git status\ngit diff --output=/tmp/leak.patch",
            "git status\ngit grep -Osh pattern",
            "git status\ngit -ccore.pager=evil log",
            "git status\nrg --pre=sh needle src/",
            "git status\nrg --hostname-bin=sh needle src/",
            "git status\nrg --hostname-bin sh needle src/",
            "echo a\necho b",
            "a\nb",
            "git status\nif true; then ls", // syntax error
        ] {
            let r = analyze(&bash_req(bad_bash));
            assert!(
                !r.safe_multiline_readonly,
                "expected safe_multiline_readonly=false for bash: {bad_bash}"
            );
        }

        // dispatch_extra routes PowerShell & multiline ops cleanly
        let raw = dispatch_extra(
            "shell.analyze_powershell",
            r#"{"command":"Get-Location\nGet-ChildItem src"}"#,
        )
        .unwrap();
        let v: serde_json::Value = serde_json::from_str(&raw).unwrap();
        assert_eq!(v["ok"], true);
        assert_eq!(v["data"]["shell"], "powershell");
        assert_eq!(v["data"]["safe_multiline_readonly"], true);

        assert!(dispatch_extra("shell.unknown", "{}").is_none());
    }

    #[test]
    fn inspect_distinguishes_simple_literal_commands_from_shell_features() {
        for simple in [
            "java -version",
            "mvn -q test",
            "git commit -m 'fix: $var * [a]'",
            "find . -name '*.java'",
            "NODE_ENV=test node -p process.env.NODE_ENV",
            "echo '$HOME'",
        ] {
            let res = inspect(&bash_req(simple));
            assert!(res.parsed, "should parse: {simple}");
            assert!(!res.has_syntax_error, "no syntax error: {simple}");
            assert!(
                !res.has_shell_features,
                "simple command should stay on fast path: {simple}"
            );
            assert_eq!(res.commands.len(), 1, "single command: {simple}");
        }

        for featured in [
            "ls sub/*.txt",
            "rm tmp/*.log",
            "FOO=bar; echo $FOO",
            "OUT=$(echo hi) && echo $OUT",
            "(cd sub && pwd)",
            "echo ok 1>/dev/null",
            "echo ok &> out.log",
            "echo hi # comment",
            "cut -d$'\\t' -f1",
            "cat <<< 'hello'",
            "for f in tmp/*.log; do rm \"$f\"; done",
            "export PATH=\"$JAVA_HOME/bin:$PATH\"",
            "source .venv/bin/activate",
            "cd sub && ls",
            "diff <(ls a) <(ls b)",
            "echo \"hello $USER\"",
            "ls ~/docs",
        ] {
            let res = inspect(&bash_req(featured));
            assert!(res.parsed, "should parse: {featured}");
            assert!(
                !res.has_syntax_error,
                "unexpected syntax error for: {featured}"
            );
            assert!(
                res.has_shell_features,
                "expected has_shell_features=true for: {featured}"
            );
        }
    }

    #[test]
    fn inspect_extracts_redirects_heredocs_assignments_and_loop_bindings() {
        let chained_hd = inspect(&bash_req("cat <<'EOF' > a.txt && pytest\nhello world\nEOF\n"));
        assert!(chained_hd.parsed && !chained_hd.has_syntax_error);
        assert_eq!(chained_hd.commands.len(), 2);
        assert_eq!(chained_hd.commands[0].name, "cat");
        assert!(chained_hd.commands[0].heredoc_quoted);
        assert_eq!(
            chained_hd.commands[0].heredoc_body.as_deref(),
            Some("hello world\n")
        );
        assert_eq!(chained_hd.commands[1].name, "pytest");
        assert!(chained_hd
            .redirects
            .iter()
            .any(|r| r.kind == "write" && r.target == "a.txt"));
        assert!(chained_hd
            .redirects
            .iter()
            .any(|r| r.kind == "heredoc" && r.quoted_heredoc));

        let redirs = inspect(&bash_req(
            "cmd < in.txt > out.txt 2>&1 && echo ok 1>/dev/null && echo err &> all.log",
        ));
        assert!(redirs.parsed && !redirs.has_syntax_error);
        assert!(redirs
            .redirects
            .iter()
            .any(|r| r.kind == "read" && r.target == "in.txt"));
        assert!(redirs
            .redirects
            .iter()
            .any(|r| r.kind == "write" && r.target == "out.txt"));
        assert!(redirs.redirects.iter().any(|r| r.kind == "fd_dup"));
        assert!(redirs
            .redirects
            .iter()
            .any(|r| r.kind == "null_device" && r.target == "/dev/null"));
        assert!(redirs
            .redirects
            .iter()
            .any(|r| r.kind == "write" && r.target == "all.log"));

        let loop_res = inspect(&bash_req("for f in tmp/*.log; do rm \"$f\"; done"));
        assert!(loop_res.parsed && loop_res.has_control_flow);
        assert_eq!(loop_res.loop_bindings.len(), 1);
        assert_eq!(loop_res.loop_bindings[0].var_name, "f");
        assert_eq!(loop_res.loop_bindings[0].items, vec!["tmp/*.log"]);
        assert!(!loop_res.loop_bindings[0].has_dynamic_item);
        assert!(loop_res.commands.iter().any(|c| c.name == "rm"));

        let assign_res = inspect(&bash_req(
            "FOO=bar; export PATH=\"$JAVA_HOME/bin:$PATH\"; BAZ=1 echo hi",
        ));
        assert!(assign_res.parsed);
        assert!(assign_res
            .assignments
            .iter()
            .any(|a| a.name == "FOO" && a.value == "bar" && a.scope == "standalone"));
        assert!(assign_res
            .assignments
            .iter()
            .any(|a| a.name == "PATH" && a.dynamic_value && a.scope == "export"));
        assert!(assign_res
            .assignments
            .iter()
            .any(|a| a.name == "BAZ" && a.value == "1" && a.scope == "prefix"));
    }

    #[test]
    fn inspect_classifies_safe_vs_unsafe_ansi_c_and_dynamic_command_names() {
        let safe_tab = inspect(&bash_req(r#"cut -d$'\t' -f1 data.tsv"#));
        assert!(safe_tab.parsed);
        assert!(safe_tab.has_ansi_c_string);
        assert!(!safe_tab.has_unsafe_ansi_c_string);

        let safe_nl = inspect(&bash_req(r#"echo $'\n\r '"#));
        assert!(safe_nl.has_ansi_c_string);
        assert!(!safe_nl.has_unsafe_ansi_c_string);

        for unsafe_ansi in [
            r#"echo $'hello\nrm -rf /'"#,
            r#"echo $'\x72\x6d'"#,
            r#"echo $'\162\155'"#,
            r#"echo $''"#,
        ] {
            let res = inspect(&bash_req(unsafe_ansi));
            assert!(
                res.has_unsafe_ansi_c_string,
                "expected has_unsafe_ansi_c_string=true for: {unsafe_ansi}"
            );
        }

        for dyn_cmd in ["$CMD arg", "\"$CMD\" arg", "$(echo rm) -rf /"] {
            let res = inspect(&bash_req(dyn_cmd));
            assert!(
                res.has_dynamic_command_name,
                "expected has_dynamic_command_name=true for: {dyn_cmd}"
            );
        }
    }

    #[test]
    fn inspect_recursively_parses_inline_shells_and_heredocs_with_depth_cap() {
        let nested_c = inspect(&bash_req(r#"bash -c "sh -c 'sudo -n true'""#));
        assert!(nested_c.parsed);
        assert!(nested_c.commands.iter().any(|c| c.name == "sudo"));

        let nested_hd = inspect(&bash_req("sh <<'EOF'\nfor x in /; do rm -rf \"$x\"; done\nEOF\n"));
        assert!(nested_hd.parsed);
        assert!(nested_hd.commands.iter().any(|c| c.name == "rm"));
        assert!(nested_hd
            .loop_bindings
            .iter()
            .any(|b| b.var_name == "x" && b.items == vec!["/"]));

        let deep_recursion = inspect(&bash_req(
            r#"sh -c "sh -c \"sh -c 'sh -c \\\"sh -c id\\\"'\"""#,
        ));
        assert!(deep_recursion.depth_exceeded);

        let nul_cmd = inspect(&bash_req("echo ok\0rm -rf /"));
        assert!(!nul_cmd.parsed);
        assert!(nul_cmd.has_syntax_error);

        let unquoted_hd_sub = inspect(&bash_req("cat <<EOF\n$(sudo id)\nEOF\n"));
        assert!(unquoted_hd_sub.has_command_substitution);
        assert!(unquoted_hd_sub.commands.iter().any(|c| c.name == "sudo" && c.in_substitution));
    }

    #[test]
    fn inspect_powershell_detects_dotnet_calls_redirects_assignments_and_loops() {
        let dotnet_bad = inspect(&ps_req("[System.IO.File]::WriteAllText('a','b')"));
        assert!(dotnet_bad.parsed);
        assert!(dotnet_bad.has_unsafe_dotnet_call);

        let dotnet_proc = inspect(&ps_req("[System.Diagnostics.Process]::Start('calc')"));
        assert!(dotnet_proc.has_unsafe_dotnet_call);

        let dotnet_short = inspect(&ps_req("[IO.File]::Delete('C:\\a.txt')"));
        assert!(dotnet_short.has_unsafe_dotnet_call);

        let safe_encoding = inspect(&ps_req(
            "[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false); Get-Location",
        ));
        assert!(safe_encoding.parsed);
        assert!(!safe_encoding.has_unsafe_dotnet_call);

        let ps_env = inspect(&ps_req("$env:FOO = 'bar'; Write-Output $env:FOO > out.txt 2>$null"));
        assert!(ps_env.parsed);
        assert!(ps_env
            .assignments
            .iter()
            .any(|a| a.name == "FOO" && a.scope == "powershell_env"));
        assert!(ps_env
            .redirects
            .iter()
            .any(|r| r.kind == "write" && r.target == "out.txt"));
        assert!(ps_env.redirects.iter().any(|r| r.kind == "null_device"));

        let ps_foreach = inspect(&ps_req("foreach ($f in @('a.log','b.log')) { Remove-Item $f }"));
        assert!(ps_foreach.parsed && ps_foreach.has_control_flow);
        assert!(ps_foreach
            .loop_bindings
            .iter()
            .any(|b| b.var_name == "f"));
        assert!(ps_foreach
            .commands
            .iter()
            .any(|c| c.name.eq_ignore_ascii_case("Remove-Item")));

        let dispatched = dispatch_extra(
            "shell.inspect",
            r#"{"command":"ls sub/*.txt","shell":"bash"}"#,
        )
        .unwrap();
        let v: serde_json::Value = serde_json::from_str(&dispatched).unwrap();
        assert_eq!(v["ok"], true);
        assert_eq!(v["data"]["parsed"], true);
        assert_eq!(v["data"]["has_shell_features"], true);
    }

    #[test]
    fn inspect_handles_xargs_builtin_eval_kind_bash_double_dash_and_powershell_encoded_command() {
        // 1. xargs unwrapping
        let xargs_rm = analyze(&bash_req("echo / | xargs -0 -n 1 rm -rf"));
        assert!(xargs_rm.has_write_or_elevation);
        assert!(xargs_rm.command_names.iter().any(|c| c == "rm"));

        let xargs_eval = inspect(&bash_req("echo id | xargs -I{} eval {}"));
        assert!(xargs_eval.has_eval_or_source);
        assert!(xargs_eval.commands.iter().any(|c| c.eval_kind == "eval"));

        // 2. Per-command eval_kind: exec true; builtin eval "id"
        let mixed = inspect(&bash_req(r#"exec true; builtin eval "rm -rf /""#));
        assert!(mixed.has_eval_or_source);
        assert_eq!(mixed.commands.len(), 2);
        assert_eq!(mixed.commands[0].eval_kind, "exec");
        assert_eq!(mixed.commands[1].eval_kind, "eval");

        // 3. bash -c -- 'sudo id' skips optional --
        let bash_dd = inspect(&bash_req("bash -c -- 'sudo id'"));
        assert!(bash_dd.commands.iter().any(|c| c.name == "sudo"));

        let sh_lc_dd = inspect(&bash_req("sh -lc -- 'rm -rf /'"));
        assert!(sh_lc_dd.commands.iter().any(|c| c.name == "rm"));

        // 4. PowerShell -enc / -ec / -e UTF-16LE Base64 ("Invoke-Expression $x")
        // UTF-16LE of "Invoke-Expression $x":
        let encoded_iex = "SQBuAHYAbwBrAGUALQBFAHgAcAByAGUAcwBzAGkAbwBuACAAJAB4AA==";
        let ps_enc = inspect(&bash_req(&format!("powershell -enc {encoded_iex}")));
        assert!(ps_enc.has_eval_or_source);
        assert!(ps_enc.commands.iter().any(|c| c.eval_kind == "eval"));

        let ps_ec = inspect(&ps_req(&format!("pwsh -ec {encoded_iex}")));
        assert!(ps_ec.has_eval_or_source);
        assert!(ps_ec.commands.iter().any(|c| c.eval_kind == "eval"));

        let ps_bad_b64 = inspect(&bash_req("powershell -e NOT_VALID_BASE64!!!"));
        assert!(ps_bad_b64.has_syntax_error);
    }

    #[test]
    fn inspect_tracks_per_arg_expansion_subshell_scopes_and_safe_git_config() {
        // 1. Single-quoted $ has arg_has_expansion = false, double-quoted $VAR has true
        let rg = inspect(&bash_req("rg 'export default$' src/"));
        assert_eq!(rg.commands.len(), 1);
        assert_eq!(rg.commands[0].arg_has_expansion, vec![false, false, false]);

        let jq = inspect(&bash_req("jq --arg k v '.[] | select(.id == $k)' data.json"));
        assert_eq!(jq.commands.len(), 1);
        assert_eq!(
            jq.commands[0].arg_has_expansion,
            vec![false, false, false, false, false, false]
        );

        let dyn_rg = inspect(&bash_req(r#"rg 'foo$' "$OUTSIDE""#));
        assert_eq!(dyn_rg.commands[0].arg_has_expansion, vec![false, false, true]);

        // 2. Subshell scope stack isolates (cd a && ...) && (cd b && ...)
        let sub = inspect(&bash_req("(cd apps/web && echo web) && (cd apps/api && echo api) && pwd"));
        assert_eq!(sub.commands.len(), 5);
        assert_eq!(sub.commands[0].subshell_scope, vec![1]);
        assert_eq!(sub.commands[1].subshell_scope, vec![1]);
        assert_eq!(sub.commands[2].subshell_scope, vec![2]);
        assert_eq!(sub.commands[3].subshell_scope, vec![2]);
        assert!(sub.commands[4].subshell_scope.is_empty());

        // 3. Safe git -c read-only keys vs dangerous core.fsmonitor
        let safe_git = analyze(&bash_req("git -c core.quotepath=false -c color.ui=never status"));
        assert!(safe_git.safe_multiline_readonly);
        assert!(!safe_git.has_write_or_elevation);

        let unsafe_git = analyze(&bash_req("git -c core.fsmonitor=evil status"));
        assert!(!unsafe_git.safe_multiline_readonly);
        assert!(unsafe_git.has_write_or_elevation);
    }
}
