(() => {
  const EXPECTED_ORIGIN = __PILOT_EXPECTED_ORIGIN__;
  const PLATFORM = __PILOT_PLATFORM__;
  if (
    typeof window === 'undefined' ||
    window !== window.top ||
    !['http:', 'https:'].includes(window.location.protocol) ||
    window.location.origin !== EXPECTED_ORIGIN
  ) {
    return;
  }
  const internals = window.__TAURI_INTERNALS__;
  if (!internals || typeof internals.invoke !== 'function') {
    return;
  }

  const invoke = (cmd, args) => internals.invoke(cmd, args || {});

  const subscribe = (eventName, callback, passPayload = true) => {
    if (typeof callback !== 'function' || typeof internals.transformCallback !== 'function') {
      return () => {};
    }
    let disposed = false;
    let eventIdPromise = null;
    const cbId = internals.transformCallback((evt) => {
      if (disposed) return;
      const payload = evt && typeof evt === 'object' && 'payload' in evt ? evt.payload : evt;
      if (passPayload) callback(payload);
      else callback();
    });
    eventIdPromise = invoke('plugin:event|listen', {
      event: eventName,
      target: { kind: 'Any' },
      handler: cbId
    }).catch(() => null);

    return () => {
      disposed = true;
      if (typeof internals.unregisterCallback === 'function') {
        try { internals.unregisterCallback(cbId); } catch (_) {}
      }
      if (eventIdPromise) {
        eventIdPromise.then((eventId) => {
          if (typeof eventId === 'number') {
            invoke('plugin:event|unlisten', { event: eventName, eventId }).catch(() => {});
          }
        });
      }
    };
  };

  Object.defineProperty(window, 'pilotDesktop', {
    configurable: false,
    enumerable: true,
    writable: false,
    value: Object.freeze({
      runtime: 'tauri',
      windowChrome: Object.freeze({
        platform: PLATFORM,
        integratedTitleBar: false
      }),
      syncTheme: (themeMode) => invoke('pilot_sync_theme', { themeMode: String(themeMode || 'system') }),
      openExternalUrl: (url) => invoke('pilot_open_external_url', { url: String(url || '') }),
      reloadWorkbench: () => invoke('pilot_reload_workbench'),
      setIdeDebugActive: (active) => invoke('pilot_set_ide_debug_active', { active: Boolean(active) }),
      onWorkbenchCommand: (cb) => subscribe('pilot-workbench-command', cb, true),
      onNavigationNotice: (cb) => subscribe('pilot-navigation-notice', cb, true),
      onBrowserOpen: (cb) => subscribe('pilot-browser-open', cb, true),
      onMobileConnection: (cb) => subscribe('pilot-mobile-open', cb, false),
      openMobileConnection: () => invoke('pilot_open_mobile_connection'),
      copyPairingCode: (code) => invoke('pilot_copy_text', { text: String(code || '') }),
      selectDirectories: () => invoke('pilot_select_directories'),
      saveSessionMarkdown: (name, text) =>
        invoke('pilot_save_session_markdown', { name: String(name || 'session.md'), text: String(text || '') }),
      readClipboardFiles: (limits) => invoke('pilot_read_clipboard_files', { limits: limits || {} }),
      showFloatingAlert: (payload) => invoke('pilot_alert_show', { payload: payload || {} }),
      dismissFloatingAlert: (id) => invoke('pilot_alert_dismiss', { id: String(id || '') }),
      showNativeNotification: (payload) =>
        invoke('pilot_send_notification', {
          title: String(payload?.title || 'Pilot'),
          body: payload?.body == null ? null : String(payload.body)
        }),
      setWindowAttention: (payload) => invoke('pilot_window_attention', { payload: payload || {} }),
      focusMainWindow: () => invoke('pilot_focus_main_window'),
      onAlertAction: (cb) => subscribe('pilot-alert-action', cb, true),
      onWindowFocusChange: (cb) => subscribe('pilot-window-focus', cb, true),
      syncDesktopRuntime: (payload) => invoke('pilot_desktop_runtime_sync', { payload: payload || {} }),
      setGlobalShortcut: (accelerator) =>
        invoke('pilot_set_global_shortcut', { accelerator: String(accelerator || '') }),
      onDesktopPreferenceAction: (cb) => subscribe('pilot-desktop-pref-action', cb, true)
    })
  });
})();
