use serde::Serialize;
use std::ffi::{CStr, CString};
use std::os::raw::c_char;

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

fn into_c_string(s: String) -> *mut c_char {
    // Strip interior NUL bytes safely so CString::new never panics.
    let sanitized = if s.as_bytes().contains(&0) {
        s.replace('\0', "")
    } else {
        s
    };
    CString::new(sanitized)
        .unwrap_or_else(|_| CString::new(r#"{"ok":false,"error":"cstring error"}"#).unwrap())
        .into_raw()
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
        "shell.analyze" => match serde_json::from_str::<pilot_shell::ShellAnalyzeRequest>(req_json) {
            Ok(req) => ok_json(pilot_shell::analyze(&req)),
            Err(e) => err_json(&format!("Invalid shell.analyze request: {e}")),
        },
        "media.inspect" => match serde_json::from_str::<pilot_media::MediaInspectRequest>(req_json) {
            Ok(req) => ok_json(pilot_media::inspect(&req)),
            Err(e) => err_json(&format!("Invalid media.inspect request: {e}")),
        },
        "media.normalize" => match serde_json::from_str::<pilot_media::MediaNormalizeRequest>(req_json) {
            Ok(req) => ok_json(pilot_media::normalize(&req)),
            Err(e) => err_json(&format!("Invalid media.normalize request: {e}")),
        },
        other => err_json(&format!("Unknown native op: {other}")),
    }
}

#[no_mangle]
pub extern "C" fn pilot_native_version() -> *mut c_char {
    into_c_string(env!("CARGO_PKG_VERSION").to_string())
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
    if op.is_null() || req_json.is_null() {
        return into_c_string(err_json("Null pointer argument"));
    }
    let result = std::panic::catch_unwind(|| {
        let op_str = CStr::from_ptr(op).to_str().unwrap_or("");
        let req_str = CStr::from_ptr(req_json).to_str().unwrap_or("{}");
        dispatch(op_str, req_str)
    });
    match result {
        Ok(json) => into_c_string(json),
        Err(_) => into_c_string(err_json("Native panic caught across FFM boundary")),
    }
}

/// Frees a C string previously returned by [`pilot_native_version`] or [`pilot_native_call`].
///
/// # Safety
/// `ptr` must be null or a pointer previously allocated by this library and not yet freed.
#[no_mangle]
pub unsafe extern "C" fn pilot_native_free(ptr: *mut c_char) {
    if !ptr.is_null() {
        let _ = CString::from_raw(ptr);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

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
}
