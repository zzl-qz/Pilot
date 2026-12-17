pub mod control;
pub mod security;

use crate::control::{
    current_epoch_millis, generate_control_token, remove_endpoint_file, write_endpoint_file,
    ActionResult, ControlError, ControlHandler, ControlServer, EndpointDescriptor, LaunchConfig,
    OpenWorkspaceRequest, StatusSnapshot,
};
use crate::security::{
    sanitize_dropped_paths, sanitize_notification_text, validate_external_http_url,
    verify_ipc_caller, NavigationDecision, WorkbenchPolicy, LOCAL_CONTROL_COOKIE_NAME,
    MAX_NOTIFICATION_BODY_LEN, MAX_NOTIFICATION_TITLE_LEN,
};
use serde::{Deserialize, Serialize};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use tauri::menu::{CheckMenuItemBuilder, MenuBuilder, MenuItemBuilder};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::webview::NewWindowResponse;
use tauri::{
    AppHandle, DragDropEvent, Emitter, Manager, RunEvent, State, Webview, WebviewUrl,
    WebviewWindow, WebviewWindowBuilder, WindowEvent,
};
use tauri_plugin_notification::NotificationExt;
use tauri_plugin_opener::OpenerExt;
use url::Url;

const MAIN_WINDOW_LABEL: &str = "main";
const TRAY_ID: &str = "pilot-tray";
const MENU_SHOW_HIDE: &str = "tray-show-hide";
const MENU_NEW_WORKSPACE: &str = "tray-new-workspace";
const MENU_MINIMIZE_TO_TRAY: &str = "tray-minimize-to-tray";
const MENU_QUIT: &str = "tray-quit";

const DEFAULT_WIDTH: f64 = 1280.0;
const DEFAULT_HEIGHT: f64 = 820.0;
const MIN_WIDTH: f64 = 720.0;
const MIN_HEIGHT: f64 = 520.0;

pub struct AppState {
    pub policy: WorkbenchPolicy,
    pub control_port: u16,
    pub endpoint_file: Option<PathBuf>,
    pub minimize_to_tray: AtomicBool,
    pub tray_available: AtomicBool,
    pub quitting: AtomicBool,
    workspace_counter: AtomicU64,
    control_server: Mutex<Option<ControlServer>>,
}

impl AppState {
    fn next_workspace_label(&self) -> String {
        let id = self.workspace_counter.fetch_add(1, Ordering::Relaxed) + 1;
        format!("workspace-{id}")
    }

    fn shutdown_resources(&self) {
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

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NotificationPayload {
    pub title: String,
    pub body: Option<String>,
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
        create_workbench_window(&self.app, &state.policy, &label, title, resolved.clone())
            .map_err(|e| ControlError::Io(e.to_string()))?;
        Ok(ActionResult {
            ok: true,
            action: "open-workspace".to_string(),
            window_label: Some(label),
            url: Some(resolved.to_string()),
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
    payload: NotificationPayload,
) -> Result<bool, String> {
    verify_webview_ipc(&webview, state.inner())?;
    let title = sanitize_notification_text(&payload.title, MAX_NOTIFICATION_TITLE_LEN);
    let effective_title = if title.is_empty() {
        "Pilot".to_string()
    } else {
        title
    };
    let mut builder = app.notification().builder().title(effective_title);
    if let Some(body) = payload.body {
        let clean_body = sanitize_notification_text(&body, MAX_NOTIFICATION_BODY_LEN);
        if !clean_body.is_empty() {
            builder = builder.body(clean_body);
        }
    }
    builder
        .show()
        .map(|_| true)
        .map_err(|e| format!("failed to show notification: {e}"))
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
    create_workbench_window(&app, &state.policy, &label, window_title, resolved.clone())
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

fn create_workbench_window(
    app: &AppHandle,
    policy: &WorkbenchPolicy,
    label: &str,
    title: &str,
    url: Url,
) -> tauri::Result<WebviewWindow> {
    let nav_policy = policy.clone();
    let nav_app = app.clone();
    let popup_policy = policy.clone();
    let popup_app = app.clone();
    let control_cookie = policy.local_control_cookie();
    let bootstrap_pending = Arc::new(AtomicBool::new(control_cookie.is_some()));
    let nav_bootstrap = Arc::clone(&bootstrap_pending);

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
        // Purge stale PILOT_LOCAL_GUARD cookies (including any persisted or mistakenly Secure
        // entries from older builds) so the freshly injected token is never shadowed or blocked.
        if let Ok(existing) = window.cookies() {
            let target_domain = cookie.domain().map(|d| d.trim_start_matches('.').to_ascii_lowercase());
            for stale in existing {
                if stale.name() == LOCAL_CONTROL_COOKIE_NAME {
                    let stale_domain = stale
                        .domain()
                        .map(|d| d.trim_start_matches('.').to_ascii_lowercase());
                    if target_domain.is_none() || stale_domain == target_domain {
                        let _ = window.delete_cookie(stale);
                    }
                }
            }
        }
        let target_nav = match window.set_cookie(cookie) {
            Ok(()) => url,
            Err(err) => {
                eprintln!(
                    "[pilot-desktop-tauri] native set_cookie failed ({err}); falling back to one-time server cookie exchange"
                );
                policy.control_exchange_url().unwrap_or(url)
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
    let new_workspace =
        match MenuItemBuilder::with_id(MENU_NEW_WORKSPACE, "新建工作区窗口").build(app) {
            Ok(item) => item,
            Err(_) => return false,
        };
    let minimize_item = match CheckMenuItemBuilder::with_id(MENU_MINIMIZE_TO_TRAY, "关闭时最小化到托盘")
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
        .item(&new_workspace)
        .separator()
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
            MENU_NEW_WORKSPACE => {
                let st = app.state::<Arc<AppState>>();
                let label = st.next_workspace_label();
                let url = st.policy.workbench_url().clone();
                let _ = create_workbench_window(app, &st.policy, &label, "Pilot Workspace", url);
            }
            MENU_MINIMIZE_TO_TRAY => {
                let st = app.state::<Arc<AppState>>();
                let prev = st.minimize_to_tray.load(Ordering::Acquire);
                st.minimize_to_tray.store(!prev, Ordering::Release);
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

    tray_builder.build(app).is_ok()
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

            let state = Arc::new(AppState {
                policy: setup_config.policy.clone(),
                control_port: bound_port,
                endpoint_file: setup_config.endpoint_file.clone(),
                minimize_to_tray: AtomicBool::new(setup_config.minimize_to_tray),
                tray_available: AtomicBool::new(false),
                quitting: AtomicBool::new(false),
                workspace_counter: AtomicU64::new(0),
                control_server: Mutex::new(Some(control_server)),
            });

            let tray_ok = setup_tray(&handle, &state);
            state.tray_available.store(tray_ok, Ordering::Release);
            if !tray_ok {
                state.minimize_to_tray.store(false, Ordering::Release);
            }

            app.manage(Arc::clone(&state));

            create_workbench_window(
                &handle,
                &state.policy,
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
            pilot_focus_window,
            pilot_set_minimize_to_tray,
            pilot_open_workspace_window
        ])
        .build(tauri::generate_context!())
        .expect("error while building Pilot Tauri desktop shell");

    app.run(|app_handle, event| match event {
        RunEvent::ExitRequested { api, .. } => {
            let state = app_handle.state::<Arc<AppState>>();
            let keep_alive = !state.quitting.load(Ordering::Acquire)
                && (cfg!(target_os = "macos")
                    || (state.minimize_to_tray.load(Ordering::Acquire)
                        && state.tray_available.load(Ordering::Acquire)));
            if keep_alive {
                api.prevent_exit();
            } else {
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
