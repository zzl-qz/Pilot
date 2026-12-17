fn main() {
    let app_manifest = tauri_build::AppManifest::new().commands(&[
        "pilot_runtime_info",
        "pilot_send_notification",
        "pilot_open_external",
        "pilot_open_external_url",
        "pilot_focus_window",
        "pilot_focus_main_window",
        "pilot_reload_workbench",
        "pilot_set_ide_debug_active",
        "pilot_open_mobile_connection",
        "pilot_sync_theme",
        "pilot_copy_text",
        "pilot_select_directories",
        "pilot_save_session_markdown",
        "pilot_read_clipboard_files",
        "pilot_alert_show",
        "pilot_alert_dismiss",
        "pilot_alert_get_state",
        "pilot_alert_resize",
        "pilot_alert_action",
        "pilot_window_attention",
        "pilot_desktop_runtime_sync",
        "pilot_set_global_shortcut",
        "pilot_set_minimize_to_tray",
        "pilot_open_workspace_window",
    ]);
    tauri_build::try_build(tauri_build::Attributes::new().app_manifest(app_manifest))
        .expect("failed to build Pilot Tauri app manifest");
}
