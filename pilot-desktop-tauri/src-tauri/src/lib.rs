pub mod alerts;
pub mod clipboard;
pub mod control;
pub mod security;

use crate::alerts::{
    compute_alert_bounds, normalize_alert_payload, AlertActionPayload, AlertQueue,
    AlertStateSnapshot, FloatingAlertInput, WorkArea, ALERT_WINDOW_LABEL,
};
use crate::clipboard::{
    read_system_clipboard_files, ClipboardFileLimits, ClipboardFilesResult,
};
use crate::control::{
    current_epoch_millis, generate_control_token, remove_endpoint_file, write_endpoint_file,
    ActionResult, ControlError, ControlHandler, ControlServer, EndpointDescriptor, LaunchConfig,
    OpenWorkspaceRequest, StatusSnapshot, SyncControlTokenRequest,
};
use crate::security::{
    sanitize_dropped_paths, sanitize_notification_text, validate_external_http_url,
    verify_ipc_caller, NavigationDecision, WorkbenchPolicy, LOCAL_CONTROL_COOKIE_NAME,
    MAX_NOTIFICATION_BODY_LEN, MAX_NOTIFICATION_TITLE_LEN,
};
use serde::{Deserialize, Serialize};
use std::path::PathBuf;
use std::str::FromStr;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use tauri::menu::{CheckMenuItem, CheckMenuItemBuilder, MenuBuilder, MenuItemBuilder};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::webview::NewWindowResponse;
use tauri::{
    AppHandle, DragDropEvent, Emitter, LogicalPosition, LogicalSize, Manager, RunEvent, State,
    Theme, UserAttentionType, Webview, WebviewUrl, WebviewWindow, WebviewWindowBuilder,
    WindowEvent, Wry,
};
use tauri_plugin_clipboard_manager::ClipboardExt;
use tauri_plugin_dialog::{DialogExt, FilePath};
use tauri_plugin_global_shortcut::{GlobalShortcutExt, Shortcut, ShortcutState};
use tauri_plugin_notification::NotificationExt;
use tauri_plugin_opener::OpenerExt;
use url::Url;

const MAIN_WINDOW_LABEL: &str = "main";
const TRAY_ID: &str = "pilot-tray";
const MENU_SHOW_HIDE: &str = "tray-show-hide";
const MENU_NEW_SESSION: &str = "tray-new-session";
const MENU_NEW_WORKSPACE: &str = "tray-new-workspace";
const MENU_MOBILE_CONNECTION: &str = "tray-mobile-connection";
const MENU_TOGGLE_DND: &str = "tray-toggle-dnd";
const MENU_TOGGLE_KEEP_AWAKE: &str = "tray-toggle-keep-awake";
const MENU_MINIMIZE_TO_TRAY: &str = "tray-minimize-to-tray";
const MENU_QUIT: &str = "tray-quit";

const DEFAULT_WIDTH: f64 = 1280.0;
const DEFAULT_HEIGHT: f64 = 820.0;
const MIN_WIDTH: f64 = 720.0;
const MIN_HEIGHT: f64 = 520.0;

const BRIDGE_JS_TEMPLATE: &str = include_str!("bridge.js");

struct TrayCheckItems {
    dnd: CheckMenuItem<Wry>,
    keep_awake: CheckMenuItem<Wry>,
    minimize_to_tray: CheckMenuItem<Wry>,
}

pub struct AppState {
    pub policy: WorkbenchPolicy,
    pub control_port: u16,
    pub endpoint_file: Option<PathBuf>,
    pub minimize_to_tray: AtomicBool,
    pub tray_available: AtomicBool,
    pub ide_debug_active: AtomicBool,
    pub quitting: AtomicBool,
    workspace_counter: AtomicU64,
    current_control_token: Mutex<Option<String>>,
    control_server: Mutex<Option<ControlServer>>,
    alerts: Mutex<AlertQueue>,
    keep_awake_guard: Mutex<Option<keepawake::KeepAwake>>,
    registered_shortcut: Mutex<Option<Shortcut>>,
    tray_items: Mutex<Option<TrayCheckItems>>,
}

impl AppState {
    fn next_workspace_label(&self) -> String {
        let id = self.workspace_counter.fetch_add(1, Ordering::Relaxed) + 1;
        format!("workspace-{id}")
    }

    fn update_control_token(&self, raw_token: &str) -> Option<cookie::Cookie<'static>> {
        let trimmed = raw_token.trim();
        if trimmed.is_empty() {
            return None;
        }
        let cookie = self.policy.build_local_control_cookie(trimmed)?;
        if let Ok(mut guard) = self.current_control_token.lock() {
            *guard = Some(trimmed.to_string());
        }
        Some(cookie)
    }

    fn current_control_cookie(&self) -> Option<cookie::Cookie<'static>> {
        let token = self
            .current_control_token
            .lock()
            .ok()
            .and_then(|guard| guard.clone())?;
        self.policy.build_local_control_cookie(&token)
    }

    fn current_control_exchange_url(&self) -> Option<Url> {
        let token = self
            .current_control_token
            .lock()
            .ok()
            .and_then(|guard| guard.clone())?;
        self.policy.build_control_exchange_url(&token)
    }

    fn shutdown_resources(&self) {
        if let Ok(mut guard) = self.keep_awake_guard.lock() {
            *guard = None;
        }
        if let Ok(mut guard) = self.control_server.lock() {
            if let Some(mut server) = guard.take() {
                server.shutdown();
            }
        }
        if let Some(ref path) = self.endpoint_file {
            remove_endpoint_file(path, std::process::id());
        }
    }
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DesktopActionResponse {
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub url: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub accelerator: Option<String>,
}

impl DesktopActionResponse {
    fn ok() -> Self {
        Self {
            ok: true,
            error: None,
            url: None,
            accelerator: None,
        }
    }

    fn err(msg: impl Into<String>) -> Self {
        Self {
            ok: false,
            error: Some(msg.into()),
            url: None,
            accelerator: None,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ThemeSyncResponse {
    pub ok: bool,
    pub theme_mode: String,
    pub dark: bool,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SelectDirectoriesResponse {
    pub ok: bool,
    pub canceled: bool,
    pub paths: Vec<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub message: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SaveMarkdownResponse {
    pub ok: bool,
    pub canceled: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub path: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AlertShowResponse {
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub id: Option<String>,
    pub count: usize,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AlertCountResponse {
    pub ok: bool,
    pub count: usize,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WindowAttentionInput {
    #[serde(default)]
    pub urgent_count: u64,
    #[serde(default)]
    pub kind: Option<String>,
    #[serde(default)]
    pub bounce: Option<bool>,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DesktopRuntimeSyncInput {
    #[serde(default)]
    pub running_count: u64,
    #[serde(default)]
    pub pending_count: u64,
    #[serde(default)]
    pub dnd_active: bool,
    #[serde(default)]
    pub keep_awake: bool,
    #[serde(default)]
    pub minimize_to_tray: bool,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct WindowFocusEventPayload {
    focused: bool,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RuntimeInfoResponse {
    pub runtime: &'static str,
    pub version: &'static str,
    pub platform: &'static str,
    pub arch: &'static str,
    pub workbench_origin: String,
    pub control_port: u16,
    pub minimize_to_tray: bool,
    pub tray_available: bool,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct FileDropPayload {
    paths: Vec<String>,
    x: f64,
    y: f64,
}

struct TauriControlHandler {
    app: AppHandle,
}

impl ControlHandler for TauriControlHandler {
    fn status(&self) -> StatusSnapshot {
        let state = self.app.state::<Arc<AppState>>();
        let open_windows = self
            .app
            .webview_windows()
            .keys()
            .cloned()
            .collect::<Vec<_>>();
        StatusSnapshot {
            ok: true,
            runtime: "tauri".to_string(),
            version: env!("CARGO_PKG_VERSION").to_string(),
            pid: std::process::id(),
            control_port: state.control_port,
            workbench_origin: state.policy.origin().to_string(),
            open_windows,
            minimize_to_tray: state.minimize_to_tray.load(Ordering::Acquire),
        }
    }

    fn focus_main(&self) -> Result<ActionResult, ControlError> {
        focus_main_window(&self.app);
        Ok(ActionResult {
            ok: true,
            action: "focus".to_string(),
            window_label: Some(MAIN_WINDOW_LABEL.to_string()),
            url: None,
        })
    }

    fn open_workspace(&self, req: OpenWorkspaceRequest) -> Result<ActionResult, ControlError> {
        let state = self.app.state::<Arc<AppState>>();
        let target = req.url.as_deref().or(req.path.as_deref());
        let resolved = state.policy.resolve_workspace_url(target)?;
        let label = state.next_workspace_label();
        let title = req
            .title
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or("Pilot Workspace");
        create_workbench_window(&self.app, state.inner(), &label, title, resolved.clone())
            .map_err(|e| ControlError::Io(e.to_string()))?;
        Ok(ActionResult {
            ok: true,
            action: "open-workspace".to_string(),
            window_label: Some(label),
            url: Some(resolved.to_string()),
        })
    }

    fn sync_control_token(
        &self,
        req: SyncControlTokenRequest,
    ) -> Result<ActionResult, ControlError> {
        let state = self.app.state::<Arc<AppState>>();
        let raw_token = req
            .control_token
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .ok_or_else(|| ControlError::BadArgs("missing controlToken".to_string()))?;
        let cookie = state
            .update_control_token(raw_token)
            .ok_or_else(|| ControlError::BadArgs("unable to construct control cookie".to_string()))?;
        let target_window = self.app.get_webview_window(MAIN_WINDOW_LABEL).or_else(|| {
            self.app
                .webview_windows()
                .into_iter()
                .find(|(label, _)| label.starts_with("workspace-"))
                .map(|(_, win)| win)
        });
        let target_label = target_window
            .as_ref()
            .map(|win| win.label().to_string())
            .unwrap_or_else(|| MAIN_WINDOW_LABEL.to_string());
        if let Some(win) = target_window {
            sync_window_control_cookie(&win, &cookie)
                .map_err(|e| ControlError::Io(e.to_string()))?;
        }
        if req.focus.unwrap_or(true) {
            focus_main_window(&self.app);
        }
        Ok(ActionResult {
            ok: true,
            action: "sync-control-token".to_string(),
            window_label: Some(target_label),
            url: None,
        })
    }

    fn request_shutdown(&self) -> Result<ActionResult, ControlError> {
        let state = self.app.state::<Arc<AppState>>();
        state.quitting.store(true, Ordering::Release);
        let app = self.app.clone();
        std::thread::spawn(move || {
            std::thread::sleep(std::time::Duration::from_millis(50));
            app.exit(0);
        });
        Ok(ActionResult {
            ok: true,
            action: "shutdown".to_string(),
            window_label: None,
            url: None,
        })
    }
}

fn verify_webview_ipc(webview: &Webview, state: &AppState) -> Result<(), String> {
    let url = webview
        .url()
        .map_err(|e| format!("UNTRUSTED_WORKBENCH: unable to resolve caller URL: {e}"))?;
    verify_ipc_caller(&state.policy, &url, webview.label(), true)
        .map_err(|e| format!("UNTRUSTED_WORKBENCH: {e}"))
}

fn verify_alert_webview_ipc(webview: &Webview) -> Result<(), String> {
    if webview.label() != ALERT_WINDOW_LABEL {
        return Err("UNTRUSTED_ALERT_WINDOW: invalid window label".to_string());
    }
    let url = webview
        .url()
        .map_err(|e| format!("UNTRUSTED_ALERT_WINDOW: unable to resolve URL: {e}"))?;
    if !is_internal_bootstrap_url(&url) {
        return Err("UNTRUSTED_ALERT_WINDOW: alert IPC requires local bundled URL".to_string());
    }
    Ok(())
}

fn desktop_platform_id() -> &'static str {
    if cfg!(target_os = "macos") {
        "darwin"
    } else if cfg!(target_os = "windows") {
        "win32"
    } else {
        "linux"
    }
}

fn build_bridge_script(policy: &WorkbenchPolicy) -> String {
    let origin_json = serde_json::to_string(policy.origin()).unwrap_or_else(|_| "\"\"".to_string());
    let platform_json =
        serde_json::to_string(desktop_platform_id()).unwrap_or_else(|_| "\"linux\"".to_string());
    BRIDGE_JS_TEMPLATE
        .replace("__PILOT_EXPECTED_ORIGIN__", &origin_json)
        .replace("__PILOT_PLATFORM__", &platform_json)
}

/// Normalizes Electron-style global shortcut strings (e.g. `CommandOrControl+Shift+P`)
/// into Tauri `global-hotkey` format (`CmdOrCtrl+Shift+P`).
pub fn normalize_shortcut_accelerator(raw: &str) -> String {
    let mut parts = Vec::new();
    for segment in raw.split('+') {
        let token = segment.trim();
        if token.is_empty() {
            continue;
        }
        let mapped = match token.to_ascii_lowercase().as_str() {
            "commandorcontrol" | "cmdorctrl" => "CmdOrCtrl",
            "command" | "cmd" | "super" | "meta" => "Super",
            "control" | "ctrl" => "Control",
            "option" | "alt" => "Alt",
            "shift" => "Shift",
            "space" => "Space",
            "return" | "enter" => "Enter",
            "esc" | "escape" => "Escape",
            "up" => "ArrowUp",
            "down" => "ArrowDown",
            "left" => "ArrowLeft",
            "right" => "ArrowRight",
            _ => token,
        };
        parts.push(mapped.to_string());
    }
    parts.join("+")
}

fn primary_work_area(app: &AppHandle) -> WorkArea {
    if let Ok(Some(monitor)) = app.primary_monitor() {
        let scale = monitor.scale_factor().max(1.0);
        let work = monitor.work_area();
        return WorkArea {
            x: (work.position.x as f64 / scale).round() as i32,
            y: (work.position.y as f64 / scale).round() as i32,
            width: (work.size.width as f64 / scale).round().max(320.0) as u32,
            height: (work.size.height as f64 / scale).round().max(240.0) as u32,
        };
    }
    WorkArea {
        x: 0,
        y: 0,
        width: 1280,
        height: 800,
    }
}

fn position_alert_window(app: &AppHandle, window: &WebviewWindow, height: u32) {
    let area = primary_work_area(app);
    let bounds = compute_alert_bounds(area, height, cfg!(target_os = "macos"));
    let _ = window.set_size(LogicalSize::new(bounds.width as f64, bounds.height as f64));
    let _ = window.set_position(LogicalPosition::new(bounds.x as f64, bounds.y as f64));
}

fn ensure_alert_window(app: &AppHandle, height: u32) -> Result<WebviewWindow, String> {
    if let Some(existing) = app.get_webview_window(ALERT_WINDOW_LABEL) {
        position_alert_window(app, &existing, height);
        return Ok(existing);
    }
    let area = primary_work_area(app);
    let bounds = compute_alert_bounds(area, height, cfg!(target_os = "macos"));
    let window = WebviewWindowBuilder::new(
        app,
        ALERT_WINDOW_LABEL,
        WebviewUrl::App("alert.html".into()),
    )
    .title("Pilot 提醒")
    .inner_size(bounds.width as f64, bounds.height as f64)
    .position(bounds.x as f64, bounds.y as f64)
    .decorations(false)
    .resizable(false)
    .minimizable(false)
    .maximizable(false)
    .skip_taskbar(true)
    .always_on_top(true)
    .focused(false)
    .visible(false)
    .on_navigation(is_internal_bootstrap_url)
    .on_new_window(|_, _| NewWindowResponse::Deny)
    .build()
    .map_err(|e| format!("failed to create alert window: {e}"))?;
    Ok(window)
}

fn sync_alert_window_visibility(app: &AppHandle, state: &Arc<AppState>) {
    let (snapshot, height, empty) = match state.alerts.lock() {
        Ok(q) => (q.snapshot(), q.height(), q.is_empty()),
        Err(_) => return,
    };
    if empty {
        if let Some(win) = app.get_webview_window(ALERT_WINDOW_LABEL) {
            let _ = win.emit("pilot-alert-state", &snapshot);
            let _ = win.hide();
        }
        return;
    }
    if let Ok(win) = ensure_alert_window(app, height) {
        let _ = win.emit("pilot-alert-state", &snapshot);
        let _ = win.show();
    }
}

#[tauri::command]
fn pilot_runtime_info(
    webview: Webview,
    state: State<'_, Arc<AppState>>,
) -> Result<RuntimeInfoResponse, String> {
    verify_webview_ipc(&webview, state.inner())?;
    Ok(RuntimeInfoResponse {
        runtime: "tauri",
        version: env!("CARGO_PKG_VERSION"),
        platform: std::env::consts::OS,
        arch: std::env::consts::ARCH,
        workbench_origin: state.policy.origin().to_string(),
        control_port: state.control_port,
        minimize_to_tray: state.minimize_to_tray.load(Ordering::Acquire),
        tray_available: state.tray_available.load(Ordering::Acquire),
    })
}

#[tauri::command]
fn pilot_send_notification(
    app: AppHandle,
    webview: Webview,
    state: State<'_, Arc<AppState>>,
    title: String,
    body: Option<String>,
) -> Result<DesktopActionResponse, String> {
    verify_webview_ipc(&webview, state.inner())?;
    let clean_title = sanitize_notification_text(&title, MAX_NOTIFICATION_TITLE_LEN);
    let effective_title = if clean_title.is_empty() {
        "Pilot".to_string()
    } else {
        clean_title
    };
    let mut builder = app.notification().builder().title(effective_title);
    if let Some(raw_body) = body {
        let clean_body = sanitize_notification_text(&raw_body, MAX_NOTIFICATION_BODY_LEN);
        if !clean_body.is_empty() {
            builder = builder.body(clean_body);
        }
    }
    match builder.show() {
        Ok(()) => Ok(DesktopActionResponse::ok()),
        Err(err) => Ok(DesktopActionResponse::err(format!(
            "系统通知发送失败：{err}"
        ))),
    }
}

#[tauri::command]
fn pilot_open_external(
    app: AppHandle,
    webview: Webview,
    state: State<'_, Arc<AppState>>,
    url: String,
) -> Result<String, String> {
    verify_webview_ipc(&webview, state.inner())?;
    let safe_url = validate_external_http_url(&url).map_err(|e| e.to_string())?;
    app.opener()
        .open_url(safe_url.as_str(), None::<&str>)
        .map_err(|e| format!("failed to open external URL: {e}"))?;
    Ok(safe_url.to_string())
}

#[tauri::command]
fn pilot_open_external_url(
    app: AppHandle,
    webview: Webview,
    state: State<'_, Arc<AppState>>,
    url: String,
) -> Result<DesktopActionResponse, String> {
    verify_webview_ipc(&webview, state.inner())?;
    let safe_url = match validate_external_http_url(&url) {
        Ok(u) => u,
        Err(err) => return Ok(DesktopActionResponse::err(err.to_string())),
    };
    match app.opener().open_url(safe_url.as_str(), None::<&str>) {
        Ok(()) => Ok(DesktopActionResponse {
            ok: true,
            error: None,
            url: Some(safe_url.to_string()),
            accelerator: None,
        }),
        Err(err) => Ok(DesktopActionResponse::err(format!(
            "无法打开外部链接：{err}"
        ))),
    }
}

#[tauri::command]
fn pilot_focus_window(
    app: AppHandle,
    webview: Webview,
    state: State<'_, Arc<AppState>>,
) -> Result<bool, String> {
    verify_webview_ipc(&webview, state.inner())?;
    focus_main_window(&app);
    Ok(true)
}

#[tauri::command]
fn pilot_focus_main_window(
    app: AppHandle,
    webview: Webview,
    state: State<'_, Arc<AppState>>,
) -> Result<DesktopActionResponse, String> {
    verify_webview_ipc(&webview, state.inner())?;
    focus_main_window(&app);
    Ok(DesktopActionResponse::ok())
}

#[tauri::command]
fn pilot_reload_workbench(
    webview: Webview,
    state: State<'_, Arc<AppState>>,
) -> Result<DesktopActionResponse, String> {
    verify_webview_ipc(&webview, state.inner())?;
    match webview.eval("window.location.reload()") {
        Ok(()) => Ok(DesktopActionResponse::ok()),
        Err(err) => Ok(DesktopActionResponse::err(format!("刷新工作台失败：{err}"))),
    }
}

#[tauri::command]
fn pilot_set_ide_debug_active(
    webview: Webview,
    state: State<'_, Arc<AppState>>,
    active: bool,
) -> Result<DesktopActionResponse, String> {
    verify_webview_ipc(&webview, state.inner())?;
    state.ide_debug_active.store(active, Ordering::Release);
    Ok(DesktopActionResponse::ok())
}

#[tauri::command]
fn pilot_open_mobile_connection(
    app: AppHandle,
    webview: Webview,
    state: State<'_, Arc<AppState>>,
) -> Result<DesktopActionResponse, String> {
    verify_webview_ipc(&webview, state.inner())?;
    if let Some(win) = app.get_webview_window(MAIN_WINDOW_LABEL) {
        let _ = win.emit("pilot-mobile-open", ());
    }
    Ok(DesktopActionResponse::ok())
}

#[tauri::command]
fn pilot_sync_theme(
    app: AppHandle,
    webview: Webview,
    state: State<'_, Arc<AppState>>,
    theme_mode: String,
) -> Result<ThemeSyncResponse, String> {
    verify_webview_ipc(&webview, state.inner())?;
    let normalized = match theme_mode.trim().to_ascii_lowercase().as_str() {
        "dark" => "dark",
        "light" => "light",
        _ => "system",
    };
    let target_theme = match normalized {
        "dark" => Some(Theme::Dark),
        "light" => Some(Theme::Light),
        _ => None,
    };
    if let Some(win) = app.get_webview_window(webview.label()) {
        let _ = win.set_theme(target_theme);
    }
    let is_dark = match normalized {
        "dark" => true,
        "light" => false,
        _ => app
            .get_webview_window(MAIN_WINDOW_LABEL)
            .and_then(|w| w.theme().ok())
            .map(|t| matches!(t, Theme::Dark))
            .unwrap_or(true),
    };
    if let Ok(mut alerts) = state.alerts.lock() {
        alerts.set_theme(if is_dark { "dark" } else { "light" });
        if !alerts.is_empty() {
            if let Some(win) = app.get_webview_window(ALERT_WINDOW_LABEL) {
                let _ = win.emit("pilot-alert-state", alerts.snapshot());
            }
        }
    }
    Ok(ThemeSyncResponse {
        ok: true,
        theme_mode: normalized.to_string(),
        dark: is_dark,
    })
}

#[tauri::command]
fn pilot_copy_text(
    app: AppHandle,
    webview: Webview,
    state: State<'_, Arc<AppState>>,
    text: String,
) -> Result<DesktopActionResponse, String> {
    verify_webview_ipc(&webview, state.inner())?;
    match app.clipboard().write_text(text) {
        Ok(()) => Ok(DesktopActionResponse::ok()),
        Err(err) => Ok(DesktopActionResponse::err(format!("写入剪贴板失败：{err}"))),
    }
}

fn file_path_to_string(fp: FilePath) -> Option<String> {
    match fp {
        FilePath::Path(p) => Some(p.to_string_lossy().into_owned()),
        FilePath::Url(u) => u
            .to_file_path()
            .ok()
            .map(|p| p.to_string_lossy().into_owned()),
    }
}

#[tauri::command]
async fn pilot_select_directories(
    app: AppHandle,
    webview: Webview,
    state: State<'_, Arc<AppState>>,
) -> Result<SelectDirectoriesResponse, String> {
    verify_webview_ipc(&webview, state.inner())?;
    let (tx, rx) = std::sync::mpsc::channel();
    app.dialog()
        .file()
        .set_title("选择项目文件夹")
        .pick_folders(move |selection| {
            let _ = tx.send(selection);
        });
    let received = tauri::async_runtime::spawn_blocking(move || rx.recv())
        .await
        .map_err(|e| format!("目录选择器任务异常：{e}"))?;
    match received {
        Ok(Some(list)) => {
            let paths = list
                .into_iter()
                .filter_map(file_path_to_string)
                .filter(|p| !p.trim().is_empty())
                .collect::<Vec<_>>();
            Ok(SelectDirectoriesResponse {
                ok: true,
                canceled: paths.is_empty(),
                paths,
                message: None,
            })
        }
        Ok(None) => Ok(SelectDirectoriesResponse {
            ok: true,
            canceled: true,
            paths: Vec::new(),
            message: None,
        }),
        Err(err) => Ok(SelectDirectoriesResponse {
            ok: false,
            canceled: false,
            paths: Vec::new(),
            message: Some(format!("打开系统目录选择器失败：{err}")),
        }),
    }
}

#[tauri::command]
async fn pilot_save_session_markdown(
    app: AppHandle,
    webview: Webview,
    state: State<'_, Arc<AppState>>,
    name: String,
    text: String,
) -> Result<SaveMarkdownResponse, String> {
    verify_webview_ipc(&webview, state.inner())?;
    let safe_name = std::path::Path::new(&name)
        .file_name()
        .and_then(|s| s.to_str())
        .filter(|s| !s.trim().is_empty())
        .unwrap_or("session.md")
        .to_string();

    let (tx, rx) = std::sync::mpsc::channel();
    app.dialog()
        .file()
        .set_title("导出会话记录")
        .set_file_name(&safe_name)
        .add_filter("Markdown", &["md"])
        .save_file(move |selection| {
            let _ = tx.send(selection);
        });
    let received = tauri::async_runtime::spawn_blocking(move || rx.recv())
        .await
        .map_err(|e| format!("保存对话框任务异常：{e}"))?;

    let target_path = match received {
        Ok(Some(fp)) => match fp.into_path() {
            Ok(path) => path,
            Err(err) => {
                return Ok(SaveMarkdownResponse {
                    ok: false,
                    canceled: false,
                    path: None,
                    error: Some(format!("无效的保存路径：{err}")),
                });
            }
        },
        Ok(None) => {
            return Ok(SaveMarkdownResponse {
                ok: true,
                canceled: true,
                path: None,
                error: None,
            });
        }
        Err(err) => {
            return Ok(SaveMarkdownResponse {
                ok: false,
                canceled: false,
                path: None,
                error: Some(format!("打开保存对话框失败：{err}")),
            });
        }
    };

    let write_path = target_path.clone();
    let write_res = tauri::async_runtime::spawn_blocking(move || std::fs::write(&write_path, text))
        .await
        .map_err(|e| format!("写入导出文件任务异常：{e}"))?;

    match write_res {
        Ok(()) => Ok(SaveMarkdownResponse {
            ok: true,
            canceled: false,
            path: Some(target_path.to_string_lossy().into_owned()),
            error: None,
        }),
        Err(err) => Ok(SaveMarkdownResponse {
            ok: false,
            canceled: false,
            path: None,
            error: Some(format!("保存文件失败：{err}")),
        }),
    }
}

#[tauri::command]
async fn pilot_read_clipboard_files(
    webview: Webview,
    state: State<'_, Arc<AppState>>,
    limits: Option<ClipboardFileLimits>,
) -> Result<ClipboardFilesResult, String> {
    verify_webview_ipc(&webview, state.inner())?;
    let res =
        tauri::async_runtime::spawn_blocking(move || read_system_clipboard_files(limits.as_ref()))
            .await
            .map_err(|e| format!("读取剪贴板文件失败：{e}"))?;
    Ok(res)
}

#[tauri::command]
fn pilot_alert_show(
    app: AppHandle,
    webview: Webview,
    state: State<'_, Arc<AppState>>,
    payload: FloatingAlertInput,
) -> Result<AlertShowResponse, String> {
    verify_webview_ipc(&webview, state.inner())?;
    let Some(item) = normalize_alert_payload(&payload) else {
        return Ok(AlertShowResponse {
            ok: false,
            id: None,
            count: 0,
            error: Some("提醒内容无效".to_string()),
        });
    };
    let auto_close_ms = item.auto_close_ms;
    let updated_at = item.updated_at;
    let (id, count) = match state.alerts.lock() {
        Ok(mut q) => q.upsert(item),
        Err(_) => {
            return Ok(AlertShowResponse {
                ok: false,
                id: None,
                count: 0,
                error: Some("提醒队列锁定失败".to_string()),
            });
        }
    };
    sync_alert_window_visibility(&app, state.inner());

    if auto_close_ms > 0 {
        let timer_app = app.clone();
        let timer_state = Arc::clone(state.inner());
        let timer_id = id.clone();
        std::thread::spawn(move || {
            std::thread::sleep(std::time::Duration::from_millis(auto_close_ms));
            let should_sync = if let Ok(mut q) = timer_state.alerts.lock() {
                let before = q.len();
                let still_same = q
                    .snapshot()
                    .items
                    .iter()
                    .any(|it| it.id == timer_id && it.updated_at == updated_at);
                if still_same {
                    q.dismiss(&timer_id);
                    q.len() != before
                } else {
                    false
                }
            } else {
                false
            };
            if should_sync {
                sync_alert_window_visibility(&timer_app, &timer_state);
            }
        });
    }

    Ok(AlertShowResponse {
        ok: true,
        id: Some(id),
        count,
        error: None,
    })
}

#[tauri::command]
fn pilot_alert_dismiss(
    app: AppHandle,
    webview: Webview,
    state: State<'_, Arc<AppState>>,
    id: String,
) -> Result<AlertCountResponse, String> {
    verify_webview_ipc(&webview, state.inner())?;
    let count = match state.alerts.lock() {
        Ok(mut q) => q.dismiss(&id),
        Err(_) => 0,
    };
    sync_alert_window_visibility(&app, state.inner());
    Ok(AlertCountResponse { ok: true, count })
}

#[tauri::command]
fn pilot_alert_get_state(
    webview: Webview,
    state: State<'_, Arc<AppState>>,
) -> Result<AlertStateSnapshot, String> {
    verify_alert_webview_ipc(&webview)?;
    let snap = state
        .alerts
        .lock()
        .map(|q| q.snapshot())
        .unwrap_or(AlertStateSnapshot {
            items: Vec::new(),
            theme: "dark".to_string(),
        });
    Ok(snap)
}

#[tauri::command]
fn pilot_alert_resize(
    app: AppHandle,
    webview: Webview,
    state: State<'_, Arc<AppState>>,
    height: u32,
) -> Result<bool, String> {
    verify_alert_webview_ipc(&webview)?;
    let clamped = state
        .alerts
        .lock()
        .map(|mut q| q.set_height(height))
        .unwrap_or(height);
    if let Some(win) = app.get_webview_window(ALERT_WINDOW_LABEL) {
        position_alert_window(&app, &win, clamped);
    }
    Ok(true)
}

#[tauri::command]
fn pilot_alert_action(
    app: AppHandle,
    webview: Webview,
    state: State<'_, Arc<AppState>>,
    payload: AlertActionPayload,
) -> Result<bool, String> {
    verify_alert_webview_ipc(&webview)?;
    match payload.action.as_str() {
        "clear-all" => {
            if let Ok(mut q) = state.alerts.lock() {
                q.clear();
            }
        }
        "dismiss" | "approve" | "reject" | "answer" | "focus-session" => {
            if let Some(ref id) = payload.id {
                if let Ok(mut q) = state.alerts.lock() {
                    q.dismiss(id);
                }
            }
        }
        _ => return Err("unsupported alert action".to_string()),
    }
    sync_alert_window_visibility(&app, state.inner());

    if payload.action == "focus-session" {
        focus_main_window(&app);
    }
    if payload.action != "dismiss" && payload.action != "clear-all" {
        if let Some(main_win) = app.get_webview_window(MAIN_WINDOW_LABEL) {
            let _ = main_win.emit("pilot-alert-action", &payload);
        }
    }
    Ok(true)
}

#[tauri::command]
fn pilot_window_attention(
    app: AppHandle,
    webview: Webview,
    state: State<'_, Arc<AppState>>,
    payload: WindowAttentionInput,
) -> Result<AlertCountResponse, String> {
    verify_webview_ipc(&webview, state.inner())?;
    let count = payload.urgent_count as usize;
    if let Some(win) = app.get_webview_window(MAIN_WINDOW_LABEL) {
        let badge = if payload.urgent_count > 0 {
            Some(payload.urgent_count as i64)
        } else {
            None
        };
        let _ = win.set_badge_count(badge);

        if payload.bounce.unwrap_or(false) && payload.urgent_count > 0 {
            let urgent = matches!(
                payload.kind.as_deref(),
                Some("approval") | Some("question") | Some("error")
            );
            let attn = if urgent {
                UserAttentionType::Critical
            } else {
                UserAttentionType::Informational
            };
            let _ = win.request_user_attention(Some(attn));
        } else if payload.urgent_count == 0 {
            let _ = win.request_user_attention(None);
        }
    }
    Ok(AlertCountResponse { ok: true, count })
}

#[tauri::command]
fn pilot_desktop_runtime_sync(
    app: AppHandle,
    webview: Webview,
    state: State<'_, Arc<AppState>>,
    payload: DesktopRuntimeSyncInput,
) -> Result<DesktopActionResponse, String> {
    verify_webview_ipc(&webview, state.inner())?;

    let effective_min =
        payload.minimize_to_tray && state.tray_available.load(Ordering::Acquire);
    state
        .minimize_to_tray
        .store(effective_min, Ordering::Release);

    if let Ok(items_guard) = state.tray_items.lock() {
        if let Some(ref items) = *items_guard {
            let _ = items.dnd.set_checked(payload.dnd_active);
            let _ = items.keep_awake.set_checked(payload.keep_awake);
            let _ = items.minimize_to_tray.set_checked(effective_min);
        }
    }

    if let Some(tray) = app.tray_by_id(TRAY_ID) {
        let mut tooltip = String::from("Pilot 工作台");
        if payload.running_count > 0 {
            tooltip.push_str(&format!(" · 运行中 {}", payload.running_count));
        }
        if payload.pending_count > 0 {
            tooltip.push_str(&format!(" · 待处理 {}", payload.pending_count));
        }
        if payload.dnd_active {
            tooltip.push_str(" · 勿扰");
        }
        let _ = tray.set_tooltip(Some(tooltip));
    }

    let need_keep_awake = payload.keep_awake && payload.running_count > 0;
    if let Ok(mut guard) = state.keep_awake_guard.lock() {
        if need_keep_awake && guard.is_none() {
            if let Ok(handle) = keepawake::Builder::default()
                .display(false)
                .idle(true)
                .sleep(true)
                .reason("Pilot 任务运行中")
                .app_name("Pilot")
                .create()
            {
                *guard = Some(handle);
            }
        } else if !need_keep_awake && guard.is_some() {
            *guard = None;
        }
    }

    Ok(DesktopActionResponse::ok())
}

#[tauri::command]
fn pilot_set_global_shortcut(
    app: AppHandle,
    webview: Webview,
    state: State<'_, Arc<AppState>>,
    accelerator: String,
) -> Result<DesktopActionResponse, String> {
    verify_webview_ipc(&webview, state.inner())?;
    let trimmed = accelerator.trim();

    if let Ok(mut prev_guard) = state.registered_shortcut.lock() {
        if let Some(prev) = prev_guard.take() {
            let _ = app.global_shortcut().unregister(prev);
        }
    }

    if trimmed.is_empty() {
        return Ok(DesktopActionResponse {
            ok: true,
            error: None,
            url: None,
            accelerator: Some(String::new()),
        });
    }

    let normalized = normalize_shortcut_accelerator(trimmed);
    let parsed = match Shortcut::from_str(&normalized) {
        Ok(s) => s,
        Err(err) => {
            return Ok(DesktopActionResponse::err(format!(
                "快捷键格式无效「{trimmed}」：{err}"
            )));
        }
    };

    match app
        .global_shortcut()
        .on_shortcut(parsed, |app_handle, _shortcut, event| {
            if event.state() == ShortcutState::Pressed {
                focus_main_window(app_handle);
            }
        }) {
        Ok(()) => {
            if let Ok(mut prev_guard) = state.registered_shortcut.lock() {
                *prev_guard = Some(parsed);
            }
            Ok(DesktopActionResponse {
                ok: true,
                error: None,
                url: None,
                accelerator: Some(trimmed.to_string()),
            })
        }
        Err(err) => Ok(DesktopActionResponse::err(format!(
            "注册全局快捷键「{trimmed}」失败（可能已被其他程序占用）：{err}"
        ))),
    }
}

#[tauri::command]
fn pilot_set_minimize_to_tray(
    webview: Webview,
    state: State<'_, Arc<AppState>>,
    enabled: bool,
) -> Result<bool, String> {
    verify_webview_ipc(&webview, state.inner())?;
    let effective = enabled && state.tray_available.load(Ordering::Acquire);
    state.minimize_to_tray.store(effective, Ordering::Release);
    Ok(effective)
}

#[tauri::command]
fn pilot_open_workspace_window(
    app: AppHandle,
    webview: Webview,
    state: State<'_, Arc<AppState>>,
    path: Option<String>,
    title: Option<String>,
) -> Result<ActionResult, String> {
    verify_webview_ipc(&webview, state.inner())?;
    let resolved = state
        .policy
        .resolve_workspace_url(path.as_deref())
        .map_err(|e| e.to_string())?;
    let label = state.next_workspace_label();
    let window_title = title
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("Pilot Workspace");
    create_workbench_window(&app, state.inner(), &label, window_title, resolved.clone())
        .map_err(|e| format!("failed to open workspace window: {e}"))?;
    Ok(ActionResult {
        ok: true,
        action: "open-workspace".to_string(),
        window_label: Some(label),
        url: Some(resolved.to_string()),
    })
}

fn focus_main_window(app: &AppHandle) {
    if let Some(window) = app.get_webview_window(MAIN_WINDOW_LABEL) {
        let _ = window.unminimize();
        let _ = window.show();
        let _ = window.set_focus();
    }
}

fn toggle_main_window(app: &AppHandle) {
    if let Some(window) = app.get_webview_window(MAIN_WINDOW_LABEL) {
        let visible = window.is_visible().unwrap_or(false);
        let minimized = window.is_minimized().unwrap_or(false);
        if visible && !minimized {
            let _ = window.hide();
        } else {
            focus_main_window(app);
        }
    }
}

fn is_internal_bootstrap_url(url: &Url) -> bool {
    match url.scheme() {
        "tauri" => url.host_str() == Some("localhost"),
        "http" | "https" => url.host_str() == Some("tauri.localhost"),
        _ => false,
    }
}

/// Normalizes a cookie retrieved from `window.cookies()` before passing it to `window.delete_cookie()`.
/// On macOS, `wry` populates `secure = Some(false)` for non-Secure cookies, and `cookie_into_wkwebview`
/// maps `Some(false)` to `NSHTTPCookieSecure = "FALSE"`, which Foundation treats as `isSecure == true`.
/// Clearing `Some(false)` to `None` ensures `delete_cookie` actually matches non-Secure HTTP cookies.
pub fn normalize_cookie_for_wry_delete(mut entry: cookie::Cookie<'static>) -> cookie::Cookie<'static> {
    if entry.secure() == Some(false) {
        entry.set_secure(None);
    }
    entry
}

/// Returns true only when an existing cookie in the WebView store matches the target
/// `PILOT_LOCAL_GUARD` cookie's value, `Secure` flag, `Path`, and `HttpOnly` attribute.
pub fn is_matching_control_cookie(
    entry: &cookie::Cookie<'_>,
    expected: &cookie::Cookie<'_>,
) -> bool {
    entry.value() == expected.value()
        && entry.secure().unwrap_or(false) == expected.secure().unwrap_or(false)
        && entry.path().unwrap_or("/") == expected.path().unwrap_or("/")
        && entry.http_only().unwrap_or(false) == expected.http_only().unwrap_or(false)
}

/// Evaluates whether the WebView cookie store has converged to a single exact
/// `PILOT_LOCAL_GUARD` cookie for `target_domain` with zero stale entries.
pub fn control_cookie_store_converged<'a, I>(
    cookies: I,
    expected: &cookie::Cookie<'_>,
    target_domain: Option<&str>,
) -> bool
where
    I: IntoIterator<Item = &'a cookie::Cookie<'static>>,
{
    let mut matched = 0usize;
    let mut stale = 0usize;
    for entry in cookies {
        if entry.name() != LOCAL_CONTROL_COOKIE_NAME {
            continue;
        }
        let entry_domain = entry
            .domain()
            .map(|d| d.trim_start_matches('.').to_ascii_lowercase());
        if target_domain.is_some() && entry_domain.as_deref() != target_domain {
            continue;
        }
        if is_matching_control_cookie(entry, expected) {
            matched += 1;
        } else {
            stale += 1;
        }
    }
    matched == 1 && stale == 0
}

/// Syncs the `PILOT_LOCAL_GUARD` cookie into the shared WebView cookie store without
/// creating a deletion race window when an identical valid cookie is already present,
/// then performs a bounded `window.cookies()` read barrier so async WebKit/WebView2
/// cookie commits settle before the caller navigates or responds HTTP 200.
fn sync_window_control_cookie(
    window: &WebviewWindow,
    cookie: &cookie::Cookie<'static>,
) -> tauri::Result<()> {
    let target_domain = cookie
        .domain()
        .map(|d| d.trim_start_matches('.').to_ascii_lowercase());
    let mut exact_valid_present = false;
    let mut purged_any = false;

    if let Ok(existing) = window.cookies() {
        for entry in existing {
            if entry.name() != LOCAL_CONTROL_COOKIE_NAME {
                continue;
            }
            let entry_domain = entry
                .domain()
                .map(|d| d.trim_start_matches('.').to_ascii_lowercase());
            if target_domain.is_some() && entry_domain != target_domain {
                continue;
            }
            if is_matching_control_cookie(&entry, cookie) && !exact_valid_present {
                exact_valid_present = true;
            } else {
                purged_any = true;
                let _ = window.delete_cookie(normalize_cookie_for_wry_delete(entry));
            }
        }
    }

    if !exact_valid_present || purged_any {
        window.set_cookie(cookie.clone())?;
        // Read-back barrier: on macOS WKHTTPCookieStore, delete_cookie/set_cookie fire
        // asynchronously with nil completion handlers. Querying window.cookies() serializes
        // behind them in the networking process IPC queue so subsequent requests see the new token.
        for attempt in 0..8 {
            if let Ok(current) = window.cookies() {
                if control_cookie_store_converged(
                    current.iter(),
                    cookie,
                    target_domain.as_deref(),
                ) {
                    break;
                }
            }
            if attempt < 7 {
                std::thread::sleep(std::time::Duration::from_millis(15));
            }
        }
    }
    Ok(())
}

/// Decides whether `RunEvent::ExitRequested` should prevent application exit.
/// Explicit quits (`Cmd+Q` / Dock Quit / `app.exit()`) happen while the main window still exists
/// (visible or hidden) or carry an exit code and must NEVER be blocked.
pub fn should_prevent_exit(
    quitting: bool,
    main_window_exists: bool,
    has_exit_code: bool,
    is_macos: bool,
    minimize_to_tray: bool,
    tray_available: bool,
) -> bool {
    if quitting || has_exit_code || main_window_exists {
        return false;
    }
    is_macos || (minimize_to_tray && tray_available)
}

fn create_workbench_window(
    app: &AppHandle,
    state: &AppState,
    label: &str,
    title: &str,
    url: Url,
) -> tauri::Result<WebviewWindow> {
    let policy = &state.policy;
    let nav_policy = policy.clone();
    let nav_app = app.clone();
    let popup_policy = policy.clone();
    let popup_app = app.clone();
    let control_cookie = state.current_control_cookie();
    let exchange_url = state.current_control_exchange_url();
    let bootstrap_pending = Arc::new(AtomicBool::new(control_cookie.is_some()));
    let nav_bootstrap = Arc::clone(&bootstrap_pending);
    let bridge_script = build_bridge_script(policy);

    let initial_url = if control_cookie.is_some() {
        // Start on local embedded placeholder so we can plant HttpOnly SameSite=Strict
        // PILOT_LOCAL_GUARD cookie before the first request reaches the strict backend.
        WebviewUrl::App("index.html".into())
    } else {
        WebviewUrl::External(url.clone())
    };

    let window = WebviewWindowBuilder::new(app, label, initial_url)
        .title(title)
        .inner_size(DEFAULT_WIDTH, DEFAULT_HEIGHT)
        .min_inner_size(MIN_WIDTH, MIN_HEIGHT)
        .resizable(true)
        .initialization_script(&bridge_script)
        .on_navigation(move |target| {
            if nav_bootstrap.load(Ordering::Acquire) && is_internal_bootstrap_url(target) {
                return true;
            }
            match nav_policy.decide_navigation(target) {
                NavigationDecision::Allow => {
                    nav_bootstrap.store(false, Ordering::Release);
                    true
                }
                NavigationDecision::OpenExternal(external) => {
                    let _ = nav_app.opener().open_url(external.as_str(), None::<&str>);
                    if let Some(main_win) = nav_app.get_webview_window(MAIN_WINDOW_LABEL) {
                        let _ = main_win.emit("pilot-navigation-notice", "已在系统默认浏览器打开外部链接");
                    }
                    false
                }
                NavigationDecision::Deny(_) => false,
            }
        })
        .on_new_window(move |target, _features| {
            if let NavigationDecision::OpenExternal(external) =
                popup_policy.decide_navigation(&target)
            {
                let _ = popup_app.opener().open_url(external.as_str(), None::<&str>);
            }
            NewWindowResponse::Deny
        })
        .build()?;

    if let Some(cookie) = control_cookie {
        let target_nav = match sync_window_control_cookie(&window, &cookie) {
            Ok(()) => url,
            Err(err) => {
                eprintln!(
                    "[pilot-desktop-tauri] native set_cookie failed ({err}); falling back to one-time server cookie exchange"
                );
                exchange_url.unwrap_or(url)
            }
        };
        bootstrap_pending.store(false, Ordering::Release);
        window.navigate(target_nav)?;
    }

    let drop_window = window.clone();
    let drop_policy = policy.clone();
    let close_app = app.clone();
    let is_main = label == MAIN_WINDOW_LABEL;

    window.on_window_event(move |event| match event {
        WindowEvent::Focused(focused) if is_main => {
            let _ = drop_window.emit(
                "pilot-window-focus",
                WindowFocusEventPayload { focused: *focused },
            );
        }
        WindowEvent::CloseRequested { api, .. } if is_main => {
            let state = close_app.state::<Arc<AppState>>();
            let hide_on_close = !state.quitting.load(Ordering::Acquire)
                && (cfg!(target_os = "macos")
                    || (state.minimize_to_tray.load(Ordering::Acquire)
                        && state.tray_available.load(Ordering::Acquire)));
            if hide_on_close {
                api.prevent_close();
                if let Some(win) = close_app.get_webview_window(MAIN_WINDOW_LABEL) {
                    let _ = win.hide();
                }
            } else {
                state.quitting.store(true, Ordering::Release);
            }
        }
        WindowEvent::DragDrop(DragDropEvent::Drop { paths, position }) => {
            let Ok(current_url) = drop_window.url() else {
                return;
            };
            if !drop_policy.is_trusted_ipc_origin(&current_url) {
                return;
            }
            let sanitized = sanitize_dropped_paths(paths.clone());
            if !sanitized.is_empty() {
                let _ = drop_window.emit(
                    "pilot://file-drop",
                    FileDropPayload {
                        paths: sanitized,
                        x: position.x,
                        y: position.y,
                    },
                );
            }
        }
        _ => {}
    });

    Ok(window)
}

fn setup_tray(app: &AppHandle, state: &Arc<AppState>) -> bool {
    let show_hide = match MenuItemBuilder::with_id(MENU_SHOW_HIDE, "显示 / 隐藏工作台").build(app) {
        Ok(item) => item,
        Err(_) => return false,
    };
    let new_session = match MenuItemBuilder::with_id(MENU_NEW_SESSION, "新建对话").build(app) {
        Ok(item) => item,
        Err(_) => return false,
    };
    let new_workspace =
        match MenuItemBuilder::with_id(MENU_NEW_WORKSPACE, "新建工作区窗口").build(app) {
            Ok(item) => item,
            Err(_) => return false,
        };
    let mobile_conn =
        match MenuItemBuilder::with_id(MENU_MOBILE_CONNECTION, "手机远程连接").build(app) {
            Ok(item) => item,
            Err(_) => return false,
        };
    let dnd_item = match CheckMenuItemBuilder::with_id(MENU_TOGGLE_DND, "勿扰模式")
        .checked(false)
        .build(app)
    {
        Ok(item) => item,
        Err(_) => return false,
    };
    let keep_awake_item =
        match CheckMenuItemBuilder::with_id(MENU_TOGGLE_KEEP_AWAKE, "运行时防休眠")
            .checked(false)
            .build(app)
        {
            Ok(item) => item,
            Err(_) => return false,
        };
    let minimize_item =
        match CheckMenuItemBuilder::with_id(MENU_MINIMIZE_TO_TRAY, "关闭时最小化到托盘")
            .checked(state.minimize_to_tray.load(Ordering::Acquire))
            .build(app)
        {
            Ok(item) => item,
            Err(_) => return false,
        };
    let quit = match MenuItemBuilder::with_id(MENU_QUIT, "退出 Pilot").build(app) {
        Ok(item) => item,
        Err(_) => return false,
    };

    let Ok(menu) = MenuBuilder::new(app)
        .item(&show_hide)
        .item(&new_session)
        .item(&new_workspace)
        .item(&mobile_conn)
        .separator()
        .item(&dnd_item)
        .item(&keep_awake_item)
        .item(&minimize_item)
        .separator()
        .item(&quit)
        .build()
    else {
        return false;
    };

    let mut tray_builder = TrayIconBuilder::with_id(TRAY_ID)
        .tooltip("Pilot 工作台")
        .menu(&menu)
        .show_menu_on_left_click(false)
        .on_menu_event(|app, event| match event.id().as_ref() {
            MENU_SHOW_HIDE => toggle_main_window(app),
            MENU_NEW_SESSION => {
                focus_main_window(app);
                if let Some(win) = app.get_webview_window(MAIN_WINDOW_LABEL) {
                    let _ = win.emit("pilot-workbench-command", "new-session");
                }
            }
            MENU_NEW_WORKSPACE => {
                let st = app.state::<Arc<AppState>>();
                let label = st.next_workspace_label();
                let url = st.policy.workbench_url().clone();
                let _ = create_workbench_window(app, st.inner(), &label, "Pilot Workspace", url);
            }
            MENU_MOBILE_CONNECTION => {
                focus_main_window(app);
                if let Some(win) = app.get_webview_window(MAIN_WINDOW_LABEL) {
                    let _ = win.emit("pilot-mobile-open", ());
                }
            }
            MENU_TOGGLE_DND => {
                if let Some(win) = app.get_webview_window(MAIN_WINDOW_LABEL) {
                    let _ = win.emit("pilot-desktop-pref-action", "toggle-dnd");
                }
            }
            MENU_TOGGLE_KEEP_AWAKE => {
                if let Some(win) = app.get_webview_window(MAIN_WINDOW_LABEL) {
                    let _ = win.emit("pilot-desktop-pref-action", "toggle-keep-awake");
                }
            }
            MENU_MINIMIZE_TO_TRAY => {
                let st = app.state::<Arc<AppState>>();
                let prev = st.minimize_to_tray.load(Ordering::Acquire);
                st.minimize_to_tray.store(!prev, Ordering::Release);
                if let Some(win) = app.get_webview_window(MAIN_WINDOW_LABEL) {
                    let _ = win.emit("pilot-desktop-pref-action", "toggle-minimize-to-tray");
                }
            }
            MENU_QUIT => {
                let st = app.state::<Arc<AppState>>();
                st.quitting.store(true, Ordering::Release);
                app.exit(0);
            }
            _ => {}
        })
        .on_tray_icon_event(|tray, event| {
            if let TrayIconEvent::Click {
                button: MouseButton::Left,
                button_state: MouseButtonState::Up,
                ..
            } = event
            {
                focus_main_window(tray.app_handle());
            }
        });

    if let Some(icon) = app.default_window_icon().cloned() {
        tray_builder = tray_builder.icon(icon);
    }

    if tray_builder.build(app).is_ok() {
        if let Ok(mut guard) = state.tray_items.lock() {
            *guard = Some(TrayCheckItems {
                dnd: dnd_item,
                keep_awake: keep_awake_item,
                minimize_to_tray: minimize_item,
            });
        }
        true
    } else {
        false
    }
}

pub fn run() {
    let config = match LaunchConfig::from_process_env() {
        Ok(cfg) => cfg,
        Err(err) => {
            eprintln!("[pilot-desktop-tauri] startup configuration error: {err}");
            std::process::exit(2);
        }
    };

    // Strip control token from process env early to prevent unintended inheritance.
    std::env::remove_var("PILOT_CONTROL_TOKEN");

    let mut builder = tauri::Builder::default()
        .plugin(tauri_plugin_clipboard_manager::init())
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_global_shortcut::Builder::new().build())
        .plugin(tauri_plugin_notification::init())
        .plugin(tauri_plugin_opener::init());

    if !config.disable_single_instance {
        builder = builder.plugin(tauri_plugin_single_instance::init(|app, _args, _cwd| {
            focus_main_window(app);
        }));
    }

    let setup_config = config.clone();
    let app = builder
        .setup(move |app| {
            let handle = app.handle().clone();
            let control_token = generate_control_token();
            let handler = Arc::new(TauriControlHandler {
                app: handle.clone(),
            });

            let control_server =
                ControlServer::start(setup_config.control_port, control_token, handler)
                    .map_err(|e| Box::<dyn std::error::Error>::from(e.to_string()))?;
            let bound_port = control_server.port();
            let server_token = control_server.token().to_string();

            let initial_control_token = setup_config.policy.control_token().map(str::to_string);
            let state = Arc::new(AppState {
                policy: setup_config.policy.clone(),
                control_port: bound_port,
                endpoint_file: setup_config.endpoint_file.clone(),
                minimize_to_tray: AtomicBool::new(setup_config.minimize_to_tray),
                tray_available: AtomicBool::new(false),
                ide_debug_active: AtomicBool::new(false),
                quitting: AtomicBool::new(false),
                workspace_counter: AtomicU64::new(0),
                current_control_token: Mutex::new(initial_control_token),
                control_server: Mutex::new(Some(control_server)),
                alerts: Mutex::new(AlertQueue::new()),
                keep_awake_guard: Mutex::new(None),
                registered_shortcut: Mutex::new(None),
                tray_items: Mutex::new(None),
            });

            let tray_ok = setup_tray(&handle, &state);
            state.tray_available.store(tray_ok, Ordering::Release);
            if !tray_ok {
                state.minimize_to_tray.store(false, Ordering::Release);
            }

            app.manage(Arc::clone(&state));

            create_workbench_window(
                &handle,
                &state,
                MAIN_WINDOW_LABEL,
                "Pilot",
                state.policy.workbench_url().clone(),
            )?;

            if let Some(ref endpoint_path) = state.endpoint_file {
                let descriptor = EndpointDescriptor {
                    pid: std::process::id(),
                    start_millis: current_epoch_millis(),
                    cdp_port: 0,
                    control_port: bound_port,
                    token: server_token,
                    runtime: "tauri".to_string(),
                    host: "localhost".to_string(),
                    workbench_origin: state.policy.origin().to_string(),
                };
                if let Err(err) = write_endpoint_file(endpoint_path, &descriptor) {
                    eprintln!("[pilot-desktop-tauri] failed to write endpoint file: {err}");
                }
            }

            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            pilot_runtime_info,
            pilot_send_notification,
            pilot_open_external,
            pilot_open_external_url,
            pilot_focus_window,
            pilot_focus_main_window,
            pilot_reload_workbench,
            pilot_set_ide_debug_active,
            pilot_open_mobile_connection,
            pilot_sync_theme,
            pilot_copy_text,
            pilot_select_directories,
            pilot_save_session_markdown,
            pilot_read_clipboard_files,
            pilot_alert_show,
            pilot_alert_dismiss,
            pilot_alert_get_state,
            pilot_alert_resize,
            pilot_alert_action,
            pilot_window_attention,
            pilot_desktop_runtime_sync,
            pilot_set_global_shortcut,
            pilot_set_minimize_to_tray,
            pilot_open_workspace_window
        ])
        .build(tauri::generate_context!())
        .expect("error while building Pilot Tauri desktop shell");

    app.run(|app_handle, event| match event {
        RunEvent::ExitRequested { code, api, .. } => {
            let state = app_handle.state::<Arc<AppState>>();
            let main_exists = app_handle.get_webview_window(MAIN_WINDOW_LABEL).is_some();
            let keep_alive = should_prevent_exit(
                state.quitting.load(Ordering::Acquire),
                main_exists,
                code.is_some(),
                cfg!(target_os = "macos"),
                state.minimize_to_tray.load(Ordering::Acquire),
                state.tray_available.load(Ordering::Acquire),
            );
            if keep_alive {
                api.prevent_exit();
            } else {
                state.quitting.store(true, Ordering::Release);
                state.shutdown_resources();
            }
        }
        RunEvent::Exit => {
            let state = app_handle.state::<Arc<AppState>>();
            state.shutdown_resources();
        }
        #[cfg(target_os = "macos")]
        RunEvent::Reopen {
            has_visible_windows: false,
            ..
        } => {
            focus_main_window(app_handle);
        }
        _ => {}
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalizes_electron_accelerators_to_tauri_shortcuts() {
        assert_eq!(
            normalize_shortcut_accelerator("CommandOrControl+Shift+P"),
            "CmdOrCtrl+Shift+P"
        );
        assert_eq!(
            normalize_shortcut_accelerator("Ctrl + Option + Space"),
            "Control+Alt+Space"
        );
        assert_eq!(
            normalize_shortcut_accelerator("Cmd+Return"),
            "Super+Enter"
        );
    }

    #[test]
    fn builds_origin_scoped_bridge_script() {
        let policy = WorkbenchPolicy::from_inputs(
            Some("http://127.0.0.1:9999/"),
            None,
            None,
            None,
            &[],
        )
        .unwrap();
        let script = build_bridge_script(&policy);
        assert!(script.contains("\"http://127.0.0.1:9999\""));
        assert!(script.contains("window.location.origin !== EXPECTED_ORIGIN"));
        assert!(script.contains("pilot_select_directories"));
        assert!(script.contains("pilot_read_clipboard_files"));
        assert!(script.contains("pilot_alert_show"));
    }

    #[test]
    fn exit_requested_allows_explicit_macos_quit_when_main_window_exists() {
        // Cmd+Q / Dock Quit while main window exists (visible or hidden) must NEVER be blocked.
        assert!(!should_prevent_exit(false, true, false, true, false, true));
        assert!(!should_prevent_exit(false, true, false, false, true, true));
        // Explicit app.exit(0) with exit code must NEVER be blocked.
        assert!(!should_prevent_exit(false, false, true, true, true, true));
        // Explicit quitting flag must NEVER be blocked.
        assert!(!should_prevent_exit(true, false, false, true, true, true));
        // Only when main window was actually destroyed and no explicit quit is active:
        assert!(should_prevent_exit(false, false, false, true, false, false));
        assert!(should_prevent_exit(false, false, false, false, true, true));
        assert!(!should_prevent_exit(false, false, false, false, false, true));
        assert!(!should_prevent_exit(false, false, false, false, true, false));
    }

    #[test]
    fn normalize_cookie_for_wry_delete_clears_explicit_false_secure_flag() {
        let http_cookie = cookie::Cookie::build((LOCAL_CONTROL_COOKIE_NAME, "old-tok"))
            .domain("127.0.0.1")
            .path("/")
            .secure(false)
            .build();
        assert_eq!(http_cookie.secure(), Some(false));
        let normalized_http = normalize_cookie_for_wry_delete(http_cookie);
        assert_eq!(normalized_http.secure(), None);

        let https_cookie = cookie::Cookie::build((LOCAL_CONTROL_COOKIE_NAME, "tls-tok"))
            .domain("127.0.0.1")
            .path("/")
            .secure(true)
            .build();
        let normalized_https = normalize_cookie_for_wry_delete(https_cookie);
        assert_eq!(normalized_https.secure(), Some(true));

        let unset_cookie = cookie::Cookie::build((LOCAL_CONTROL_COOKIE_NAME, "plain-tok"))
            .domain("127.0.0.1")
            .path("/")
            .build();
        let normalized_unset = normalize_cookie_for_wry_delete(unset_cookie);
        assert_eq!(normalized_unset.secure(), None);
    }

    #[test]
    fn app_state_token_rotation_updates_future_workspace_window_cookie_and_exchange_url() {
        let policy = WorkbenchPolicy::from_inputs(
            Some("http://127.0.0.1:9999/"),
            None,
            Some("initial-token-1"),
            None,
            &[],
        )
        .unwrap();
        let state = AppState {
            policy,
            control_port: 54321,
            endpoint_file: None,
            minimize_to_tray: AtomicBool::new(false),
            tray_available: AtomicBool::new(false),
            ide_debug_active: AtomicBool::new(false),
            quitting: AtomicBool::new(false),
            workspace_counter: AtomicU64::new(0),
            current_control_token: Mutex::new(Some("initial-token-1".to_string())),
            control_server: Mutex::new(None),
            alerts: Mutex::new(AlertQueue::new()),
            keep_awake_guard: Mutex::new(None),
            registered_shortcut: Mutex::new(None),
            tray_items: Mutex::new(None),
        };

        assert_eq!(
            state.current_control_cookie().unwrap().value(),
            "initial-token-1"
        );
        let rotated = state
            .update_control_token("  rotated-token-2  ")
            .expect("rotated cookie");
        assert_eq!(rotated.value(), "rotated-token-2");
        assert_eq!(rotated.secure(), None);
        assert_eq!(
            state.current_control_cookie().unwrap().value(),
            "rotated-token-2"
        );
        assert_eq!(
            state.current_control_exchange_url().unwrap().as_str(),
            "http://127.0.0.1:9999/?controlToken=rotated-token-2"
        );
        // Blank token must be rejected without clobbering the active token
        assert!(state.update_control_token("   ").is_none());
        assert_eq!(
            state.current_control_cookie().unwrap().value(),
            "rotated-token-2"
        );
    }

    #[test]
    fn is_matching_control_cookie_rejects_mismatched_path_or_httponly_or_secure() {
        let policy = WorkbenchPolicy::from_inputs(
            Some("http://127.0.0.1:9999/"),
            None,
            Some("tok-abc"),
            None,
            &[],
        )
        .unwrap();
        let expected = policy.local_control_cookie().unwrap();

        let exact = cookie::Cookie::build((LOCAL_CONTROL_COOKIE_NAME, "tok-abc"))
            .domain("127.0.0.1")
            .path("/")
            .http_only(true)
            .secure(false)
            .build();
        assert!(is_matching_control_cookie(&exact, &expected));

        let wrong_path = cookie::Cookie::build((LOCAL_CONTROL_COOKIE_NAME, "tok-abc"))
            .domain("127.0.0.1")
            .path("/api")
            .http_only(true)
            .build();
        assert!(!is_matching_control_cookie(&wrong_path, &expected));

        let non_httponly = cookie::Cookie::build((LOCAL_CONTROL_COOKIE_NAME, "tok-abc"))
            .domain("127.0.0.1")
            .path("/")
            .http_only(false)
            .build();
        assert!(!is_matching_control_cookie(&non_httponly, &expected));

        let wrong_secure = cookie::Cookie::build((LOCAL_CONTROL_COOKIE_NAME, "tok-abc"))
            .domain("127.0.0.1")
            .path("/")
            .http_only(true)
            .secure(true)
            .build();
        assert!(!is_matching_control_cookie(&wrong_secure, &expected));

        assert!(control_cookie_store_converged(
            [&exact],
            &expected,
            Some("127.0.0.1")
        ));
        assert!(!control_cookie_store_converged(
            [&exact, &wrong_path],
            &expected,
            Some("127.0.0.1")
        ));
        assert!(!control_cookie_store_converged(
            [&exact, &exact],
            &expected,
            Some("127.0.0.1")
        ));
    }
}
