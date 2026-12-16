mod powershell;

use serde::{Deserialize, Serialize};
use std::collections::BTreeSet;
use tree_sitter::{Node, Parser};

pub(crate) const MAX_AST_DEPTH: usize = 256;
pub(crate) const MAX_AST_NODES: usize = 100_000;
const MAX_COMMAND_BYTES: usize = 512 * 1024;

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

/// Extension dispatcher for Phase-2 PowerShell & safe multiline AST operations.
pub fn dispatch_extra(op: &str, req_json: &str) -> Option<String> {
    match op {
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
        if a == "--no-pager" {
            i += 1;
            continue;
        }
        if a.starts_with('-') {
            // Reject `-c`, `-c<k>=<v>`, `--paginate`, `--exec-path`, `--git-dir`, `--work-tree`, etc.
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
}
