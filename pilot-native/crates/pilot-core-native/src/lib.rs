use serde::Serialize;
use std::any::Any;
use std::ffi::{CStr, CString};
use std::os::raw::c_char;
use std::panic::{catch_unwind, AssertUnwindSafe};

const MAX_OP_BYTES: usize = 128;
const MAX_REQ_JSON_BYTES: usize = 64 * 1024 * 1024;
const MAX_PANIC_MSG_CHARS: usize = 200;

#[derive(Serialize)]
struct Envelope<T: Serialize> {
    ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    data: Option<T>,
    #[serde(skip_serializing_if = "Option::is_none")]
    error: Option<String>,
}

fn ok_json<T: Serialize>(value: T) -> String {
    serde_json::to_string(&Envelope {
        ok: true,
        data: Some(value),
        error: None,
    })
    .unwrap_or_else(|e| err_json(&format!("Serialization error: {e}")))
}

fn err_json(msg: &str) -> String {
    serde_json::to_string(&Envelope::<()> {
        ok: false,
        data: None,
        error: Some(msg.to_string()),
    })
    .unwrap_or_else(|_| r#"{"ok":false,"error":"internal serialization failure"}"#.to_string())
}

fn fallback_error_c_string() -> *mut c_char {
    c"{\"ok\":false,\"error\":\"cstring error\"}".to_owned().into_raw()
}

fn into_c_string(s: String) -> *mut c_char {
    // Strip interior NUL bytes safely so CString::new never panics.
    let sanitized = if s.as_bytes().contains(&0) {
        s.replace('\0', "")
    } else {
        s
    };
    CString::new(sanitized)
        .map(CString::into_raw)
        .unwrap_or_else(|_| fallback_error_c_string())
}

fn format_panic_message(payload: &(dyn Any + Send)) -> String {
    let raw = if let Some(s) = payload.downcast_ref::<&str>() {
        *s
    } else if let Some(s) = payload.downcast_ref::<String>() {
        s.as_str()
    } else {
        "unknown panic payload"
    };
    let mut cleaned = String::new();
    for (idx, ch) in raw.chars().enumerate() {
        if idx >= MAX_PANIC_MSG_CHARS {
            cleaned.push('…');
            break;
        }
        cleaned.push(if ch.is_control() { ' ' } else { ch });
    }
    format!("Native panic caught across FFM boundary: {}", cleaned.trim())
}

fn run_ffi_guarded<F>(f: F) -> *mut c_char
where
    F: FnOnce() -> String,
{
    match catch_unwind(AssertUnwindSafe(|| into_c_string(f()))) {
        Ok(ptr) => ptr,
        Err(payload) => {
            let msg = format_panic_message(payload.as_ref());
            catch_unwind(AssertUnwindSafe(|| into_c_string(err_json(&msg))))
                .unwrap_or(std::ptr::null_mut())
        }
    }
}

pub fn dispatch(op: &str, req_json: &str) -> String {
    match op {
        "ast.extract" => match serde_json::from_str::<pilot_ast::AstExtractRequest>(req_json) {
            Ok(req) => ok_json(pilot_ast::extract(&req)),
            Err(e) => err_json(&format!("Invalid ast.extract request: {e}")),
        },
        "search.content" => match serde_json::from_str::<pilot_search::SearchContentRequest>(req_json) {
            Ok(req) => match pilot_search::search_content(&req) {
                Ok(res) => ok_json(res),
                Err(e) => err_json(&e),
            },
            Err(e) => err_json(&format!("Invalid search.content request: {e}")),
        },
        "search.files" => match serde_json::from_str::<pilot_search::SearchFilesRequest>(req_json) {
            Ok(req) => match pilot_search::search_files(&req) {
                Ok(res) => ok_json(res),
                Err(e) => err_json(&e),
            },
            Err(e) => err_json(&format!("Invalid search.files request: {e}")),
        },
        "search.ide" => match serde_json::from_str::<pilot_search::IdeSearchRequest>(req_json) {
            Ok(req) => match pilot_search::search_ide(&req) {
                Ok(res) => ok_json(res),
                Err(e) => err_json(&e),
            },
            Err(e) => err_json(&format!("Invalid search.ide request: {e}")),
        },
        "glob.files" => match serde_json::from_str::<pilot_search::GlobFilesRequest>(req_json) {
            Ok(req) => match pilot_search::glob_files(&req) {
                Ok(res) => ok_json(res),
                Err(e) => err_json(&e),
            },
            Err(e) => err_json(&format!("Invalid glob.files request: {e}")),
        },
        "watch.start" => match serde_json::from_str::<pilot_watch::WatchStartRequest>(req_json) {
            Ok(req) => match pilot_watch::start_watch(&req) {
                Ok(res) => ok_json(res),
                Err(e) => err_json(&e),
            },
            Err(e) => err_json(&format!("Invalid watch.start request: {e}")),
        },
        "watch.drain" => match serde_json::from_str::<pilot_watch::WatchHandleRequest>(req_json) {
            Ok(req) => ok_json(pilot_watch::drain_watch(&req)),
            Err(e) => err_json(&format!("Invalid watch.drain request: {e}")),
        },
        "watch.stop" => match serde_json::from_str::<pilot_watch::WatchHandleRequest>(req_json) {
            Ok(req) => ok_json(pilot_watch::stop_watch(&req)),
            Err(e) => err_json(&format!("Invalid watch.stop request: {e}")),
        },
        "sys.awake_acquire" => match pilot_sys::acquire_awake() {
            Ok(status) => ok_json(status),
            Err(e) => err_json(&e),
        },
        "sys.awake_status" => ok_json(pilot_sys::awake_status()),
        "sys.awake_release" => ok_json(pilot_sys::release_awake()),
        "sys.port_inspect" => match serde_json::from_str::<pilot_sys::PortInspectRequest>(req_json) {
            Ok(req) => ok_json(pilot_sys::inspect_port(req.port)),
            Err(e) => err_json(&format!("Invalid sys.port_inspect request: {e}")),
        },
        "sys.signal_process" => match serde_json::from_str::<pilot_sys::SignalProcessRequest>(req_json) {
            Ok(req) => ok_json(pilot_sys::signal_process(&req)),
            Err(e) => err_json(&format!("Invalid sys.signal_process request: {e}")),
        },
        "git.diff" => match serde_json::from_str::<pilot_git::UnifiedDiffRequest>(req_json) {
            Ok(req) => match pilot_git::create_unified_diff(&req) {
                Ok(res) => ok_json(res),
                Err(e) => err_json(&e),
            },
            Err(e) => err_json(&format!("Invalid git.diff request: {e}")),
        },
        "git.repo_info" => match serde_json::from_str::<pilot_git::RepoInfoRequest>(req_json) {
            Ok(req) => ok_json(pilot_git::repo_info(&req)),
            Err(e) => err_json(&format!("Invalid git.repo_info request: {e}")),
        },
        "git.ls_files" => match serde_json::from_str::<pilot_git::LsFilesRequest>(req_json) {
            Ok(req) => match pilot_git::ls_files(&req) {
                Ok(res) => ok_json(res),
                Err(e) => err_json(&e),
            },
            Err(e) => err_json(&format!("Invalid git.ls_files request: {e}")),
        },
        "git.status_porcelain" | "git.log_recent" | "git.worktrees" | "git.working_diff" => {
            pilot_git::dispatch_extra(op, req_json)
                .unwrap_or_else(|| err_json(&format!("Unhandled native git op: {op}")))
        }
        "nlp.count_tokens" => match serde_json::from_str::<pilot_nlp::CountTokensRequest>(req_json) {
            Ok(req) => ok_json(pilot_nlp::count_tokens(&req)),
            Err(e) => err_json(&format!("Invalid nlp.count_tokens request: {e}")),
        },
        "nlp.count_tokens_batch" => match serde_json::from_str::<pilot_nlp::CountTokensBatchRequest>(req_json) {
            Ok(req) => ok_json(pilot_nlp::count_tokens_batch(&req)),
            Err(e) => err_json(&format!("Invalid nlp.count_tokens_batch request: {e}")),
        },
        "nlp.bm25_rank" => match serde_json::from_str::<pilot_nlp::Bm25RankRequest>(req_json) {
            Ok(req) => ok_json(pilot_nlp::bm25_rank(&req)),
            Err(e) => err_json(&format!("Invalid nlp.bm25_rank request: {e}")),
        },
        "nlp.index_upsert" | "nlp.index_delete" | "nlp.hybrid_search" => {
            pilot_nlp::dispatch_extra(op, req_json)
                .unwrap_or_else(|| err_json(&format!("Unhandled native nlp op: {op}")))
        }
        "shell.analyze" => match serde_json::from_str::<pilot_shell::ShellAnalyzeRequest>(req_json) {
            Ok(req) => ok_json(pilot_shell::analyze(&req)),
            Err(e) => err_json(&format!("Invalid shell.analyze request: {e}")),
        },
        "shell.inspect"
        | "shell.analyze_powershell"
        | "shell.analyze_v2"
        | "shell.safe_multiline"
        | "shell.safe_multiline_readonly" => pilot_shell::dispatch_extra(op, req_json)
            .unwrap_or_else(|| err_json(&format!("Unhandled native shell op: {op}"))),
        "media.inspect" => match serde_json::from_str::<pilot_media::MediaInspectRequest>(req_json) {
            Ok(req) => ok_json(pilot_media::inspect(&req)),
            Err(e) => err_json(&format!("Invalid media.inspect request: {e}")),
        },
        "media.normalize" => match serde_json::from_str::<pilot_media::MediaNormalizeRequest>(req_json) {
            Ok(req) => ok_json(pilot_media::normalize(&req)),
            Err(e) => err_json(&format!("Invalid media.normalize request: {e}")),
        },
        "pdf.render_document" => match serde_json::from_str::<pilot_pdf::RenderDocumentRequest>(req_json) {
            Ok(req) => match pilot_pdf::render_document(&req) {
                Ok(res) => ok_json(res),
                Err(e) => err_json(&e),
            },
            Err(e) => err_json(&format!("Invalid pdf.render_document request: {e}")),
        },
        "websearch.query" => match serde_json::from_str::<pilot_websearch::WebSearchQueryRequest>(req_json) {
            Ok(req) => match pilot_websearch::query(&req) {
                Ok(res) => ok_json(res),
                Err(e) => err_json(&e),
            },
            Err(e) => err_json(&format!("Invalid websearch.query request: {e}")),
        },
        "websearch.extract_markdown" => match serde_json::from_str::<pilot_websearch::ExtractMarkdownRequest>(req_json) {
            Ok(req) => match pilot_websearch::extract_markdown(&req) {
                Ok(res) => ok_json(res),
                Err(e) => err_json(&e),
            },
            Err(e) => err_json(&format!("Invalid websearch.extract_markdown request: {e}")),
        },
        other => err_json(&format!("Unknown native op: {other}")),
    }
}

#[no_mangle]
pub extern "C" fn pilot_native_version() -> *mut c_char {
    catch_unwind(AssertUnwindSafe(|| {
        into_c_string(env!("CARGO_PKG_VERSION").to_string())
    }))
    .unwrap_or_else(|_| {
        catch_unwind(AssertUnwindSafe(|| c"0.0.0".to_owned().into_raw()))
            .unwrap_or(std::ptr::null_mut())
    })
}

/// Dispatches a JSON-encoded native operation across the C ABI boundary.
///
/// # Safety
/// `op` and `req_json` must either be null or valid NUL-terminated UTF-8 C strings.
/// The returned pointer must be freed by the caller with [`pilot_native_free`].
#[no_mangle]
pub unsafe extern "C" fn pilot_native_call(
    op: *const c_char,
    req_json: *const c_char,
) -> *mut c_char {
    run_ffi_guarded(|| {
        if op.is_null() || req_json.is_null() {
            return err_json("Null pointer argument");
        }
        let op_bytes = CStr::from_ptr(op).to_bytes();
        if op_bytes.len() > MAX_OP_BYTES {
            return err_json("Operation name exceeds safety limit");
        }
        let req_bytes = CStr::from_ptr(req_json).to_bytes();
        if req_bytes.len() > MAX_REQ_JSON_BYTES {
            return err_json("Request payload exceeds 64 MiB safety limit");
        }
        let Ok(op_str) = std::str::from_utf8(op_bytes) else {
            return err_json("Invalid UTF-8 in op argument");
        };
        let Ok(req_str) = std::str::from_utf8(req_bytes) else {
            return err_json("Invalid UTF-8 in request JSON");
        };
        dispatch(op_str, req_str)
    })
}

/// Frees a C string previously returned by [`pilot_native_version`] or [`pilot_native_call`].
///
/// # Safety
/// `ptr` must be null or a pointer previously allocated by this library and not yet freed.
#[no_mangle]
pub unsafe extern "C" fn pilot_native_free(ptr: *mut c_char) {
    if !ptr.is_null() {
        let _ = catch_unwind(AssertUnwindSafe(|| {
            let _ = CString::from_raw(ptr);
        }));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    unsafe fn take_c_string(ptr: *mut c_char) -> String {
        assert!(!ptr.is_null());
        let s = CStr::from_ptr(ptr).to_str().unwrap().to_string();
        pilot_native_free(ptr);
        s
    }

    #[test]
    fn dispatches_ast_and_unknown_op_safely() {
        let out = dispatch(
            "ast.extract",
            r#"{"ext":"java","content":"class Demo { void hi() {} }","include_identifiers":true}"#,
        );
        let parsed: serde_json::Value = serde_json::from_str(&out).unwrap();
        assert_eq!(parsed["ok"], true);
        assert_eq!(parsed["data"]["supported"], true);

        let err = dispatch("no.such.op", "{}");
        let parsed_err: serde_json::Value = serde_json::from_str(&err).unwrap();
        assert_eq!(parsed_err["ok"], false);
    }

    #[test]
    fn ffi_handles_version_null_invalid_utf8_oversized_and_free_null() {
        unsafe {
            pilot_native_free(std::ptr::null_mut());

            let ver = take_c_string(pilot_native_version());
            assert_eq!(ver, env!("CARGO_PKG_VERSION"));

            let null_op = take_c_string(pilot_native_call(std::ptr::null(), c"{}".as_ptr()));
            let v: serde_json::Value = serde_json::from_str(&null_op).unwrap();
            assert_eq!(v["ok"], false);
            assert!(v["error"].as_str().unwrap().contains("Null pointer"));

            let null_req = take_c_string(pilot_native_call(c"sys.awake_status".as_ptr(), std::ptr::null()));
            let v: serde_json::Value = serde_json::from_str(&null_req).unwrap();
            assert_eq!(v["ok"], false);

            // Invalid UTF-8 in request must fail cleanly rather than silently becoming "{}"
            let bad_utf8: [u8; 3] = [0xff, 0xfe, 0x00];
            let bad_res = take_c_string(pilot_native_call(
                c"sys.awake_status".as_ptr(),
                bad_utf8.as_ptr().cast(),
            ));
            let v: serde_json::Value = serde_json::from_str(&bad_res).unwrap();
            assert_eq!(v["ok"], false);
            assert!(v["error"].as_str().unwrap().contains("Invalid UTF-8"));

            // Oversized operation name rejected cleanly
            let long_op = CString::new("a".repeat(MAX_OP_BYTES + 1)).unwrap();
            let over_res = take_c_string(pilot_native_call(long_op.as_ptr(), c"{}".as_ptr()));
            let v: serde_json::Value = serde_json::from_str(&over_res).unwrap();
            assert_eq!(v["ok"], false);
            assert!(v["error"].as_str().unwrap().contains("Operation name exceeds"));
        }
    }

    #[test]
    fn ffi_guard_converts_panic_into_json_error_without_aborting() {
        let ptr = run_ffi_guarded(|| -> String {
            panic!("simulated internal boom");
        });
        let json = unsafe { take_c_string(ptr) };
        let v: serde_json::Value = serde_json::from_str(&json).unwrap();
        assert_eq!(v["ok"], false);
        assert!(
            v["error"]
                .as_str()
                .unwrap()
                .contains("simulated internal boom"),
            "unexpected panic error: {json}"
        );
    }

    #[test]
    fn into_c_string_strips_interior_nul_without_panicking() {
        let ptr = into_c_string("hello\0world".to_string());
        let s = unsafe { take_c_string(ptr) };
        assert_eq!(s, "helloworld");
    }

    #[test]
    fn dispatches_pdf_render_and_websearch_ops_safely() {
        let pdf_out = dispatch(
            "pdf.render_document",
            r##"{"title":"FFI Smoke","markdown":"# Hello\n\nWorld"}"##,
        );
        let pdf_json: serde_json::Value = serde_json::from_str(&pdf_out).unwrap();
        assert_eq!(pdf_json["ok"], true, "pdf render failed: {pdf_out}");
        assert_eq!(pdf_json["data"]["engine"], "typst");
        assert_eq!(pdf_json["data"]["pages"], 1);

        let md_out = dispatch(
            "websearch.extract_markdown",
            r#"{"html":"<html><head><title>Hi</title></head><body><article><h1>Hello</h1><p>Body</p></article></body></html>"}"#,
        );
        let md_json: serde_json::Value = serde_json::from_str(&md_out).unwrap();
        assert_eq!(md_json["ok"], true, "extract_markdown failed: {md_out}");
        assert!(md_json["data"]["markdown"]
            .as_str()
            .unwrap()
            .contains("# Hello"));

        let ssrf_out = dispatch(
            "websearch.extract_markdown",
            r#"{"url":"http://127.0.0.1:8080/secret","fetch":true}"#,
        );
        let ssrf_json: serde_json::Value = serde_json::from_str(&ssrf_out).unwrap();
        assert_eq!(ssrf_json["ok"], false);

        let empty_q = dispatch("websearch.query", r#"{"query":"   "}"#);
        let empty_json: serde_json::Value = serde_json::from_str(&empty_q).unwrap();
        assert_eq!(empty_json["ok"], false);
    }

    #[test]
    fn dispatches_phase2_git_ops_end_to_end() {
        let cwd = std::env::current_dir().unwrap();
        let ws = cwd.to_string_lossy().to_string();

        let status_raw = dispatch(
            "git.status_porcelain",
            &serde_json::json!({ "workspace": ws, "limit": 200, "include_untracked": true })
                .to_string(),
        );
        let status_v: serde_json::Value = serde_json::from_str(&status_raw).unwrap();
        assert_eq!(status_v["ok"], true, "git.status_porcelain failed: {status_raw}");
        assert_eq!(status_v["data"]["is_git_repo"], true);
        assert!(status_v["data"]["entries"].is_array());

        let log_raw = dispatch(
            "git.log_recent",
            &serde_json::json!({ "workspace": ws, "limit": 5 }).to_string(),
        );
        let log_v: serde_json::Value = serde_json::from_str(&log_raw).unwrap();
        assert_eq!(log_v["ok"], true, "git.log_recent failed: {log_raw}");
        assert_eq!(log_v["data"]["is_git_repo"], true);
        assert!(!log_v["data"]["commits"].as_array().unwrap().is_empty());

        let wt_raw = dispatch(
            "git.worktrees",
            &serde_json::json!({ "workspace": ws }).to_string(),
        );
        let wt_v: serde_json::Value = serde_json::from_str(&wt_raw).unwrap();
        assert_eq!(wt_v["ok"], true, "git.worktrees failed: {wt_raw}");
        assert_eq!(wt_v["data"]["is_git_repo"], true);
        assert!(!wt_v["data"]["worktrees"].as_array().unwrap().is_empty());

        let diff_raw = dispatch(
            "git.working_diff",
            &serde_json::json!({ "workspace": ws, "against": "head", "context_lines": 3 })
                .to_string(),
        );
        let diff_v: serde_json::Value = serde_json::from_str(&diff_raw).unwrap();
        assert_eq!(diff_v["ok"], true, "git.working_diff failed: {diff_raw}");
        assert_eq!(diff_v["data"]["is_git_repo"], true);
        assert!(diff_v["data"]["files"].is_array());

        let bad = dispatch("git.status_porcelain", "{not-json");
        let bad_v: serde_json::Value = serde_json::from_str(&bad).unwrap();
        assert_eq!(bad_v["ok"], false);
    }

    #[test]
    fn dispatches_phase2_nlp_hybrid_index_ops_end_to_end() {
        let dir = std::env::temp_dir().join(format!(
            "pilot-core-native-nlp-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        let dir_str = dir.to_string_lossy().to_string();

        let upsert_raw = dispatch(
            "nlp.index_upsert",
            &serde_json::json!({
                "index_dir": dir_str,
                "namespace": "dispatch-e2e",
                "documents": [
                    {
                        "id": "doc-1",
                        "title": "PaymentGateway 超时重试",
                        "body": "Use exponential backoff when retrying network timeouts.",
                        "tags": "project",
                        "updated_at": "2026-12-16"
                    }
                ]
            })
            .to_string(),
        );
        let upsert_v: serde_json::Value = serde_json::from_str(&upsert_raw).unwrap();
        assert_eq!(upsert_v["ok"], true, "nlp.index_upsert failed: {upsert_raw}");
        assert_eq!(upsert_v["data"]["indexed"], 1);

        let search_raw = dispatch(
            "nlp.hybrid_search",
            &serde_json::json!({
                "index_dir": dir_str,
                "namespace": "dispatch-e2e",
                "query": "gateway retry 超时",
                "limit": 5,
                "filter_tag": "project"
            })
            .to_string(),
        );
        let search_v: serde_json::Value = serde_json::from_str(&search_raw).unwrap();
        assert_eq!(search_v["ok"], true, "nlp.hybrid_search failed: {search_raw}");
        let hits = search_v["data"]["hits"].as_array().unwrap();
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0]["id"], "doc-1");

        let del_raw = dispatch(
            "nlp.index_delete",
            &serde_json::json!({
                "index_dir": dir_str,
                "namespace": "dispatch-e2e",
                "ids": ["doc-1"]
            })
            .to_string(),
        );
        let del_v: serde_json::Value = serde_json::from_str(&del_raw).unwrap();
        assert_eq!(del_v["ok"], true, "nlp.index_delete failed: {del_raw}");
        assert_eq!(del_v["data"]["deleted"], 1);

        let after_raw = dispatch(
            "nlp.hybrid_search",
            &serde_json::json!({
                "index_dir": dir_str,
                "namespace": "dispatch-e2e",
                "query": "gateway retry"
            })
            .to_string(),
        );
        let after_v: serde_json::Value = serde_json::from_str(&after_raw).unwrap();
        assert_eq!(after_v["ok"], true);
        assert!(after_v["data"]["hits"].as_array().unwrap().is_empty());

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn dispatches_phase2_shell_powershell_and_multiline_ops_end_to_end() {
        let ps_safe_raw = dispatch(
            "shell.analyze_powershell",
            r#"{"command":"Get-Location\nGet-ChildItem src\ngit status -s"}"#,
        );
        let ps_safe_v: serde_json::Value = serde_json::from_str(&ps_safe_raw).unwrap();
        assert_eq!(ps_safe_v["ok"], true, "shell.analyze_powershell failed: {ps_safe_raw}");
        assert_eq!(ps_safe_v["data"]["shell"], "powershell");
        assert_eq!(ps_safe_v["data"]["parsed"], true);
        assert_eq!(ps_safe_v["data"]["safe_multiline_readonly"], true);

        let ps_bad_raw = dispatch(
            "shell.analyze_powershell",
            r#"{"command":"Invoke-Expression $payload"}"#,
        );
        let ps_bad_v: serde_json::Value = serde_json::from_str(&ps_bad_raw).unwrap();
        assert_eq!(ps_bad_v["ok"], true);
        assert_eq!(ps_bad_v["data"]["has_eval_or_source"], true);
        assert_eq!(ps_bad_v["data"]["safe_multiline_readonly"], false);

        for op in [
            "shell.analyze",
            "shell.analyze_v2",
            "shell.safe_multiline",
            "shell.safe_multiline_readonly",
        ] {
            let safe_raw = dispatch(
                op,
                r#"{"command":"git status -s\ngit log -n 3 --oneline","shell":"bash"}"#,
            );
            let safe_v: serde_json::Value = serde_json::from_str(&safe_raw).unwrap();
            assert_eq!(safe_v["ok"], true, "{op} failed: {safe_raw}");
            assert_eq!(safe_v["data"]["safe_multiline_readonly"], true, "{op} safe check failed");

            let bad_raw = dispatch(
                op,
                r#"{"command":"git status -s\nrm -rf target","shell":"bash"}"#,
            );
            let bad_v: serde_json::Value = serde_json::from_str(&bad_raw).unwrap();
            assert_eq!(bad_v["ok"], true);
            assert_eq!(bad_v["data"]["safe_multiline_readonly"], false, "{op} deny check failed");
        }

        let inspect_raw = dispatch(
            "shell.inspect",
            r#"{"command":"for f in tmp/*.log; do rm \"$f\"; done","shell":"bash"}"#,
        );
        let inspect_v: serde_json::Value = serde_json::from_str(&inspect_raw).unwrap();
        assert_eq!(inspect_v["ok"], true, "shell.inspect failed: {inspect_raw}");
        assert_eq!(inspect_v["data"]["parsed"], true);
        assert_eq!(inspect_v["data"]["has_shell_features"], true);
        assert_eq!(inspect_v["data"]["has_control_flow"], true);
        assert_eq!(inspect_v["data"]["loop_bindings"][0]["var_name"], "f");
    }
}
