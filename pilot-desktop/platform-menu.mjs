/** macOS 保留原生 Zoom；Windows/Linux 明确执行最大化与还原。 */
export function windowSizeMenuItem(platform = process.platform) {
  if (platform === 'darwin') return { role: 'zoom', label: '调整窗口大小' };
  return {
    label: '最大化 / 还原',
    click(_item, window) {
      if (!window || window.isDestroyed()) return;
      if (window.isMaximized()) window.unmaximize();
      else window.maximize();
    }
  };
}

function isPrimaryModifier(input, platform = process.platform) {
  return platform === 'darwin'
    ? Boolean(input?.meta && !input?.control)
    : Boolean(input?.control && !input?.meta);
}

/** 主工作台快捷键明确指定目标，避免焦点在内置浏览器时刷新错页面。 */
export function workbenchShortcut(input, platform = process.platform, options = {}) {
  if (input?.type !== 'keyDown' || input.isComposing || input.alt || input.isAutoRepeat) return null;
  const key = String(input.key || '').toLowerCase();
  if (key === 'f5' && !input.meta && !input.control) {
    // IDE 调试会话进行中（VS Code 键位）F5 属于 Debug Resume，桌面层不得抢占成刷新；Shift+F5 仍为重新载入。
    if (options.debugActive && !input.shift) return null;
    return input.shift ? 'reload' : 'refresh';
  }
  if (!isPrimaryModifier(input, platform) || key !== 'r') return null;
  return input.shift ? 'force-reload' : 'reload';
}

/** 内置浏览器标签快捷键按平台区分 Cmd / Ctrl，避免 macOS 上 Ctrl+W/L/T 误触。 */
export function browserTabShortcut(input, platform = process.platform) {
  if (input?.type !== 'keyDown' || input.isComposing || input.alt || input.shift || input.isAutoRepeat) return null;
  if (!isPrimaryModifier(input, platform)) return null;
  const key = String(input.key || '').toLowerCase();
  if (key === 'l') return 'focus-address';
  if (key === 't') return 'new-tab';
  if (key === 'w') return 'close-tab';
  return null;
}

export function workbenchMenuItems(dispatch, { debugActive = false } = {}) {
  return [
    // IDE 调试态下 F5 归 Debug Resume，菜单不再声明该加速器（点击入口保留）
    { id: 'workbench-refresh', label: '刷新工作台数据', accelerator: debugActive ? undefined : 'F5', click: () => dispatch('refresh') },
    { id: 'workbench-reload', label: '重新载入工作台界面', accelerator: 'CommandOrControl+R', click: () => dispatch('reload') }
  ];
}

/** 三平台原生应用菜单模板（纯函数可离线单测）。 */
export function buildApplicationMenuTemplate({ platform = process.platform, actions = {}, debugActive = false } = {}) {
  const isMac = platform === 'darwin';
  const dispatch = (command) => actions.dispatchWorkbench?.(command);
  const reconnect = () => actions.reconnect?.();
  const exportDiagnostics = () => actions.exportDiagnostics?.();
  const openMobile = () => actions.openMobile?.();
  const showAbout = () => actions.showAbout?.();
  const toggleDevTools = () => actions.toggleDevTools?.();

  return [
    ...(isMac ? [{
      label: 'Pilot',
      submenu: [
        { role: 'about', label: '关于 Pilot' },
        { type: 'separator' },
        { id: 'app-export-diagnostics', label: '导出脱敏诊断快照…', click: exportDiagnostics },
        { type: 'separator' },
        { role: 'hide', label: '隐藏 Pilot' },
        { role: 'hideOthers', label: '隐藏其他' },
        { role: 'unhide', label: '全部显示' },
        { type: 'separator' },
        { role: 'quit', label: '退出 Pilot' }
      ]
    }] : [{
      label: '文件',
      submenu: [
        { id: 'file-new-session', label: '新建任务', accelerator: 'CommandOrControl+N', click: () => dispatch('new-session') },
        { id: 'file-reconnect', label: '重新连接服务', click: reconnect },
        { id: 'file-export-diagnostics', label: '导出脱敏诊断快照…', click: exportDiagnostics },
        { type: 'separator' },
        { role: 'quit', label: '退出 Pilot' }
      ]
    }]),
    {
      label: '编辑',
      submenu: [
        { role: 'undo', label: '撤销' },
        { role: 'redo', label: '重做' },
        { type: 'separator' },
        { role: 'cut', label: '剪切' },
        { role: 'copy', label: '复制' },
        { role: 'paste', label: '粘贴' },
        ...(isMac ? [{ role: 'pasteAndMatchStyle', label: '粘贴并匹配样式' }] : [{ role: 'delete', label: '删除' }]),
        { role: 'selectAll', label: '全选' }
      ]
    },
    {
      label: '视图',
      submenu: [
        ...workbenchMenuItems(dispatch, { debugActive }),
        { id: 'workbench-force-reload', label: '强制重新载入（忽略缓存）', accelerator: 'CommandOrControl+Shift+R', click: () => dispatch('force-reload') },
        { id: 'workbench-reconnect', label: '重新连接服务', click: reconnect },
        { type: 'separator' },
        { role: 'zoomIn', label: '放大界面' },
        { role: 'zoomOut', label: '缩小界面' },
        { role: 'resetZoom', label: '恢复实际大小' },
        { type: 'separator' },
        { role: 'togglefullscreen', label: '进入全屏' }
      ]
    },
    {
      label: '设备',
      submenu: [{ id: 'device-mobile-connect', label: '连接手机…', click: openMobile }]
    },
    {
      label: '窗口',
      submenu: [
        { role: 'minimize', label: '最小化' },
        windowSizeMenuItem(platform),
        ...(isMac ? [{ role: 'front', label: '前置全部窗口' }] : []),
        { type: 'separator' },
        { role: 'close', label: '关闭窗口' }
      ]
    },
    {
      label: '帮助',
      submenu: [
        { id: 'help-reconnect', label: '重新连接服务', click: reconnect },
        { id: 'diagnostics-export', label: '导出脱敏诊断快照…', click: exportDiagnostics },
        { type: 'separator' },
        {
          id: 'help-toggle-devtools',
          label: '切换开发者工具',
          accelerator: isMac ? 'Alt+Command+I' : 'Control+Shift+I',
          click: toggleDevTools
        },
        ...(!isMac ? [{ type: 'separator' }, { id: 'help-about', label: '关于 Pilot', click: showAbout }] : [])
      ]
    }
  ];
}
