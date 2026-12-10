import { saveSessionMarkdown } from './session-export.mjs';
import { brandedExecutableFor } from './branded-launch.mjs';
import { selectProjectDirectories } from './directory-picker.mjs';
import { installMicrophonePermissions } from './media-permission.mjs';
import { configuredWorkbenchUrl, extractWorkbenchBootstrap, installLocalControlCookie, workbenchOrigin, workbenchIpc, installWorkbenchNavigation } from './workbench-security.mjs';
import { app, BrowserWindow, WebContentsView, ipcMain, session, Menu, Tray, globalShortcut, powerSaveBlocker, nativeImage, nativeTheme, systemPreferences, dialog, clipboard, ClipboardItem, Notification, screen } from 'electron';
import { createDesktopAlertManager } from './desktop-alerts.mjs';
import {
  DEFAULT_WINDOW_BOUNDS,
  MIN_WINDOW_HEIGHT,
  MIN_WINDOW_WIDTH,
  buildDesktopDiagnosticSnapshot,
  buildTrayMenuTemplate,
  createCrashRecoveryPolicy,
  createElementPicker,
  createMainProcessErrorHandler,
  createOfflineReconnector,
  createPowerAwakeController,
  createShutdownCoordinator,
  createStartupTracker,
  createThemeSyncController,
  createWindowStateStore,
  exportDesktopDiagnostics,
  formatTrayStatus,
  normalizeWindowBounds,
  sanitizeDesktopText,
  shouldHideOnClose,
  writeFileAtomic,
  writeJsonAtomic
} from './desktop-shell.mjs';
import { readClipboardFiles } from './clipboard-files.mjs';
import { startBrowserControl } from './browser-control.mjs';
import { randomBytes, randomInt } from 'node:crypto';
import net from 'node:net';
import { mkdirSync, readFileSync, rmSync, existsSync } from 'node:fs';
import { readFile } from 'node:fs/promises';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { hostname, homedir, release as osRelease } from 'node:os';
import {
  clampStageBounds,
  formatPageLogs,
  isDangerousDownloadExtension,
  isMarkerUrl,
  markerPath,
  normalizeDesktopUserAgent,
  partitionName,
  sanitizeDiagnosticUrl,
  sanitizeDownloadFilename,
  userPageUrl
} from './protocol.mjs';
import { isSelfOrInternalRecent, removeRecentByUrl, sanitizeRecents, upsertRecent } from './recent-filter.mjs';
import { buildRecoveryExportUrl, isValidRecoveryExportUrl, offlinePage } from './offline-page.mjs';
import { browserTabShortcut, buildApplicationMenuTemplate, workbenchShortcut } from './platform-menu.mjs';


const startup = createStartupTracker();
startup.mark('mainEvaluated');

const here = dirname(fileURLToPath(import.meta.url));
const smoke = process.env.PILOT_DESKTOP_SMOKE === '1';
const rawWorkbenchUrl = configuredWorkbenchUrl();
const { url: workbenchUrl, controlToken: workbenchControlToken } = extractWorkbenchBootstrap(rawWorkbenchUrl, process.env);
delete process.env.PILOT_CONTROL_TOKEN;
const origin = workbenchOrigin(workbenchUrl);
const diagnosticEvents = [];
function recordDiagnosticEvent(kind, detail = '') {
  diagnosticEvents.push({
    at: new Date().toISOString(),
    kind: String(kind || 'event'),
    detail: String(detail || '').slice(0, 500)
  });
  if (diagnosticEvents.length > 200) diagnosticEvents.shift();
}
function currentScrubOptions() {
  return {
    homeDir: homedir(),
    secrets: [token, workbenchControlToken].filter(Boolean)
  };
}

app.setName('Pilot');
let pendingFocusOnReady = false;
const singleInstanceLocked = smoke || process.env.PILOT_DISABLE_SINGLE_INSTANCE === '1' || app.requestSingleInstanceLock();
if (!singleInstanceLocked) {
  app.exit(0);
  process.exit(0);
}
if (!smoke && process.env.PILOT_DISABLE_SINGLE_INSTANCE !== '1') {
  app.on('second-instance', () => {
    if (shell && !shell.isDestroyed()) focusMainShell();
    else pendingFocusOnReady = true;
  });
}
if (process.env.PILOT_DISABLE_SINGLE_INSTANCE === '1') process.stderr.write('PILOT_DISABLE_SINGLE_INSTANCE is enabled; single-instance protection is disabled.\n');
// 旧版本用过 com.pilot.desktop；Windows 会把任务栏图钉/图标缓存绑在这个 AUMID 上，
// 于是升级到 Pilot.exe 后仍复用 Electron 图标。改成品牌专用 ID，让任务栏重新按 Pilot 取图标。
if (process.platform === 'win32') app.setAppUserModelId('com.pilot.desktop.pilot');
const fatalErrorHandler = createMainProcessErrorHandler({
  smoke,
  onRecord: (kind, detail) => recordDiagnosticEvent(kind, detail),
  onWriteLog: (line) => process.stderr.write(line),
  onShowDialog: (kind, summary) => {
    if (!app.isReady()) return;
    const suffix = kind === 'uncaughtException'
      ? '\n\n桌面壳将清理资源并退出，避免在异常状态下继续运行。详细堆栈已写入进程错误日志。'
      : '\n\n详细堆栈已写入进程错误日志。';
    dialog.showErrorBox('Pilot 桌面端发生异常', `${kind}: ${summary}${suffix}`);
  },
  onShutdown: async (reason) => {
    quitting = true;
    if (typeof shutdownCoordinator !== 'undefined' && shutdownCoordinator) {
      await shutdownCoordinator.run(reason);
    } else {
      try { clearEndpoint(); } catch (endpointError) { recordDiagnosticEvent('clear-endpoint-failed', endpointError?.message || String(endpointError)); }
    }
  },
  onExit: (code) => {
    try { app.exit(code); } catch { process.exit(code); }
  }
});
process.on('uncaughtException', (error) => {
  fatalErrorHandler.handleUncaughtException(error);
});
process.on('unhandledRejection', (error) => {
  fatalErrorHandler.handleUnhandledRejection(error);
});

let cachedBrowserHomeKey = '';
let cachedBrowserHomeDir = '';
function browserHome() {
  const envHome = process.env.PILOT_BROWSER_HOME || '';
  const key = `${envHome}\0${process.cwd()}`;
  if (cachedBrowserHomeDir && cachedBrowserHomeKey === key) return cachedBrowserHomeDir;
  let resolved = '';
  if (envHome) {
    resolved = envHome;
  } else {
    const starts = [process.cwd(), here];
    for (const start of starts) {
      let dir = start;
      for (let i = 0; i < 6; i++) {
        if (existsSync(join(dir, 'pom.xml')) && existsSync(join(dir, 'pilot-server', 'pom.xml'))) {
          resolved = join(dir, '.pilot', 'browser');
          break;
        }
        const parent = dirname(dir);
        if (parent === dir) break;
        dir = parent;
      }
      if (resolved) break;
    }
    if (!resolved) resolved = join(here, '.pilot', 'browser');
  }
  cachedBrowserHomeKey = key;
  cachedBrowserHomeDir = resolved;
  return resolved;
}

function stateDir() {
  if (process.env.PILOT_BROWSER_HOME) return process.env.PILOT_BROWSER_HOME;
  try {
    const userData = app.getPath('userData');
    if (userData) return userData;
  } catch { /* 回退到 browserHome */ }
  return browserHome();
}

function defaultEndpointFile() {
  if (process.env.PILOT_DESKTOP_ENDPOINT) return process.env.PILOT_DESKTOP_ENDPOINT;
  if (process.env.PILOT_BROWSER_HOME) return join(process.env.PILOT_BROWSER_HOME, 'desktop-browser.json');
  const base = process.platform === 'win32' && process.env.LOCALAPPDATA
    ? join(process.env.LOCALAPPDATA, 'Pilot') : join(homedir(), '.pilot');
  return join(base, 'run', 'desktop-browser.json');
}

const cdpDisabled = process.env.PILOT_DESKTOP_DISABLE_CDP === '1';
let cdpPort = 0;
if (!cdpDisabled) {
  cdpPort = Number(process.env.PILOT_DESKTOP_CDP_PORT) || (42000 + randomInt(20000));
  try {
    cdpPort = await availableCdpPort(cdpPort);
  } catch {
    /* 端口探测失败时回退原端口 */
  }
  app.commandLine.appendSwitch('remote-debugging-port', String(cdpPort));
  app.commandLine.appendSwitch('remote-debugging-address', '127.0.0.1');
}
startup.mark('cdpPortReady', cdpDisabled ? null : undefined);

const token = randomBytes(24).toString('hex');
const tabs = new Map();
const sessionTabs = new Map();
let shell = null;
let activeId = null;
let workspace = '';
let activeProfileId = 'default';
const knownProfiles = new Set(['default', 'work', 'personal']);
let endpointFile = '';
let latestStageBounds = null;
let recentsMutated = false;
const recents = [];
const tabsByContentsId = new Map();
const hookedSessions = new WeakSet();

const workbench = workbenchIpc(ipcMain, () => shell, workbenchUrl);

function activeTab() {
  return tabs.get(activeId) || null;
}

function isBlankOrMarkerUrl(url) {
  return !url || url === 'about:blank' || isMarkerUrl(url);
}

function shellContentSize() {
  if (!shell || shell.isDestroyed()) return { width: 0, height: 0 };
  if (typeof shell.getContentBounds === 'function') {
    const rect = shell.getContentBounds();
    if (rect && Number.isFinite(rect.width) && Number.isFinite(rect.height)) {
      return { width: Math.max(0, Math.round(rect.width)), height: Math.max(0, Math.round(rect.height)) };
    }
  }
  const [width, height] = shell.getContentSize();
  return { width: Math.max(0, Math.round(width)), height: Math.max(0, Math.round(height)) };
}

function restoreShellFocusIfLost(contents) {
  try {
    if (!contents || contents.isDestroyed() || !contents.isFocused?.()) return;
    if (shell && !shell.isDestroyed() && !shell.webContents.isDestroyed() && shell.isFocused()) {
      shell.webContents.focus();
    }
  } catch { /* 忽略销毁中的焦点恢复异常 */ }
}

function detachView(tab, { captureCover = true } = {}) {
  if (!tab || tab.detached) return;
  const contents = tab.view?.webContents;
  const alive = Boolean(contents && !contents.isDestroyed());
  if (alive) restoreShellFocusIfLost(contents);
  const currentUrl = alive ? contents.getURL() : '';
  if (isBlankOrMarkerUrl(currentUrl)) tab.cover = null;
  else if (captureCover && tab.attached && alive) rememberCover(tab);
  if (tab.attached && shell && !shell.isDestroyed()) {
    try { shell.contentView.removeChildView(tab.view); } catch { /* 视图已从窗口移除 */ }
    tab.attached = false;
  }
  if (alive) tab.view.setVisible(false);
}

function hideInactiveViews() {
  for (const tab of tabs.values()) {
    if (tab.detached || tab.id === activeId) continue;
    detachView(tab, { captureCover: true });
  }
}

function availableCdpPort(requested) {
  return new Promise((resolve, reject) => {
    const server = net.createServer();
    server.once('error', error => {
      if (error.code !== 'EADDRINUSE') return reject(error);
      server.removeAllListeners('error');
      server.once('error', reject);
      server.listen(0, '127.0.0.1');
    });
    server.listen(requested, '127.0.0.1', () => {
      const port = server.address().port;
      server.close(error => error ? reject(error) : resolve(port));
    });
  });
}

function historyOf(contents) {
  if (!contents || contents.isDestroyed()) return { canGoBack: false, canGoForward: false };
  const history = contents.navigationHistory;
  return { canGoBack: Boolean(history?.canGoBack?.()), canGoForward: Boolean(history?.canGoForward?.()) };
}

function tabTitle(tab) {
  const contents = tab?.view?.webContents;
  if (!contents || contents.isDestroyed()) return '新标签';
  const url = contents.getURL();
  const title = contents.getTitle();
  if (isBlankOrMarkerUrl(url) || !title || title === 'pilot' || title === '新标签') {
    try {
      const host = new URL(url).hostname;
      if (host && !isBlankOrMarkerUrl(url)) return host;
    } catch { /* 还没有地址 */ }
    return '新标签';
  }
  return title;
}

function tabSummary(tab) {
  const contents = tab.view.webContents;
  const alive = Boolean(contents && !contents.isDestroyed());
  return {
    id: tab.id,
    targetId: alive ? contents.getOrCreateDevToolsTargetId() : '',
    title: tabTitle(tab),
    url: alive ? contents.getURL() : '',
    loading: Boolean(alive && contents.isLoading()),
    favicon: tab.favicon || '',
    sessionId: tab.sessionId || null,
    ownerSessionId: tab.ownerSessionId || null,
    agentId: tab.agentId || '',
    label: tab.label || '',
    detached: Boolean(tab.detached),
    emulated: tab.emulated || null,
    agentControlled: Boolean(tab.agentControlled),
    controlStatus: tab.controlStatus || '',
    openedBy: tab.openedBy || 'unknown',
    profileId: tab.profileId || activeProfileId
  };
}

function state() {
  const current = activeTab();
  const currentContents = current?.view?.webContents;
  const alive = Boolean(currentContents && !currentContents.isDestroyed());
  const nav = alive ? historyOf(currentContents) : { canGoBack: false, canGoForward: false };
  return {
    tabs: [...tabs.values()].filter((tab) => tab.view?.webContents && !tab.view.webContents.isDestroyed()).map(tabSummary),
    activeId,
    url: alive ? currentContents.getURL() : '',
    canGoBack: nav.canGoBack,
    canGoForward: nav.canGoForward,
    loading: Boolean(alive && currentContents.isLoading()),
    cover: current && !current.attached ? current.cover || null : null,
    emulated: current?.emulated || null,
    error: current?.loadError || '',
    recents: recents.slice(0, 8),
    activeProfileId,
    profiles: [...knownProfiles]
  };
}

function recentsFile() {
  return join(stateDir(), 'recents.json');
}

async function loadRecentsAsync() {
  const primary = recentsFile();
  for (const file of [primary, join(browserHome(), 'recents.json')]) {
    try {
      const data = JSON.parse(await readFile(file, 'utf8'));
      if (!Array.isArray(data)) continue;
      const { items, changed } = sanitizeRecents(data, origin, 12);
      if (recentsMutated) return;
      recents.splice(0, recents.length, ...items);
      if (changed || file !== primary) {
        await writeJsonAtomic(primary, recents.slice(0, 12)).catch(() => {});
      }
      return;
    } catch {
      // 第一次打开没有这份记录
    }
  }
}

function saveRecents() {
  return writeJsonAtomic(recentsFile(), recents.slice(0, 12)).catch(() => {
    // 写失败不影响浏览
  });
}

function rememberRecent(contents) {
  if (!contents || contents.isDestroyed()) return;
  const url = contents.getURL();
  const rawTitle = contents.getTitle() || '';
  if (isSelfOrInternalRecent(url, rawTitle, origin)) {
    const { items, changed } = upsertRecent(recents, { url, title: rawTitle, favicon: '' }, origin, 12);
    if (changed) {
      recentsMutated = true;
      recents.splice(0, recents.length, ...items);
      void saveRecents();
    }
    return;
  }
  let title = rawTitle;
  if (!title || title === url || title === 'pilot' || title === '新标签') {
    try { title = new URL(url).hostname; } catch { title = url; }
  }
  const tab = tabsByContentsId.get(contents.id);
  const favicon = tab?.favicon || '';
  const { items, changed } = upsertRecent(recents, { url, title, favicon }, origin, 12);
  if (changed) {
    recentsMutated = true;
    recents.splice(0, recents.length, ...items);
    void saveRecents();
  }
}

function broadcast() {
  if (shell && !shell.isDestroyed()) {
    workbench.send('pilot-browser-state', state());
  }
}

function place(tab) {
  hideInactiveViews();
  if (!tab || tab.detached || tab.view.webContents.isDestroyed()) return;
  const currentUrl = tab.view.webContents.getURL();
  const contentSize = shellContentSize();
  const rawBounds = tab.bounds || latestStageBounds || { x: 0, y: 0, width: 0, height: 0, visible: false };
  const bounds = clampStageBounds(rawBounds, contentSize.width, contentSize.height);
  const minimized = Boolean(shell && !shell.isDestroyed() && shell.isMinimized?.());
  const show = tab.id === activeId
    && bounds.visible
    && !isBlankOrMarkerUrl(currentUrl)
    && Boolean(shell && !shell.isDestroyed() && !minimized);
  if (show) {
    if (!tab.attached && shell) {
      shell.contentView.addChildView(tab.view);
      tab.attached = true;
    }
    tab.view.setVisible(true);
    tab.view.setBounds({ x: bounds.x, y: bounds.y, width: bounds.width, height: bounds.height });
    tab.coverSeq = (tab.coverSeq || 0) + 1;
    tab.cover = null;
    return;
  }
  detachView(tab, { captureCover: !isBlankOrMarkerUrl(currentUrl) });
}

function rememberCover(tab) {
  if (!tab || tab.covering || tab.detached || !tab.attached || tab.view.webContents.isDestroyed()) return;
  const currentUrl = tab.view.webContents.getURL();
  if (isBlankOrMarkerUrl(currentUrl)) {
    tab.cover = null;
    return;
  }
  const seq = ++tab.coverSeq;
  tab.covering = true;
  tab.view.webContents.capturePage().then((image) => {
    if (tabs.get(tab.id) !== tab || tab.coverSeq !== seq || tab.attached || tab.detached || tab.view.webContents.isDestroyed()) return;
    if (isBlankOrMarkerUrl(tab.view.webContents.getURL())) return;
    if (typeof image?.isEmpty === 'function' && image.isEmpty()) return;
    tab.cover = image.toDataURL();
    broadcast();
  }).catch(() => {
    // 页面正在关闭
  }).finally(() => {
    tab.covering = false;
  });
}

function pushLog(list, item) {
  list.push(item);
  if (list.length > 200) list.shift();
}

function hookPageSession(ses) {
  if (hookedSessions.has(ses)) return;
  hookedSessions.add(ses);
  const note = (details) => {
    const tab = details.webContentsId == null ? null : tabsByContentsId.get(details.webContentsId);
    if (!tab || !details.url || details.url.startsWith('data:')) return;
    const entry = {
      method: details.method,
      url: details.url,
      statusCode: details.statusCode || 0,
      error: details.error || ''
    };
    pushLog(tab.network, entry);
    if (shell && !shell.isDestroyed() && tab.id === activeId) {
      workbench.send('pilot-browser-log', { network: true, line: formatPageLogs([entry], 'network') });
    }
  };
  ses.webRequest.onCompleted(note);
  ses.webRequest.onErrorOccurred(note);
  ses.on('will-download', (_event, item) => {
    const dir = join(browserHome(), 'downloads');
    mkdirSync(dir, { recursive: true });
    const name = sanitizeDownloadFilename(item.getFilename());
    if (isDangerousDownloadExtension(name)) {
      item.cancel();
      if (shell && !shell.isDestroyed()) {
        workbench.send('pilot-browser-download', {
          state: 'blocked',
          name,
          error: `已阻止高风险可执行或脚本文件下载（${name}）`
        });
      }
      return;
    }
    const savePath = join(dir, `${Date.now()}-${name}`);
    item.setSavePath(savePath);
    item.once('done', (_done, downloadState) => {
      if (shell && !shell.isDestroyed()) {
        workbench.send('pilot-browser-download', { state: downloadState, name, path: savePath });
      }
    });
  });
}

function wire(tab) {
  const contents = tab.view.webContents;
  tabsByContentsId.set(contents.id, tab);
  const refresh = () => broadcast();
  const navigated = () => {
    if (tab.id === activeId) place(tab);
    rememberRecent(contents);
    refresh();
  };
  const noted = () => {
    rememberRecent(contents);
    refresh();
  };
  contents.on('did-navigate', navigated);
  contents.on('did-navigate-in-page', refresh);
  contents.on('page-title-updated', noted);
  contents.on('did-start-loading', () => {
    tab.loadError = '';
    refresh();
  });
  contents.on('did-stop-loading', refresh);
  contents.on('did-fail-load', (_event, code, description, url, isMainFrame) => {
    if (!isMainFrame || code === -3) return;
    tab.loadError = description ? `${description}（${url || ''}）` : `页面没有打开（${code}）`;
    refresh();
  });
  contents.on('render-process-gone', (_event, details) => {
    tab.agentControlled = false;
    tab.controlStatus = '';
    if (!quitting && details?.reason !== 'clean-exit') {
      tab.loadError = `网页进程意外中断（${details?.reason || 'unknown'}），请重新加载该标签`;
      recordDiagnosticEvent('tab-render-process-gone', `tab=${tab.id} reason=${details?.reason || 'unknown'} exitCode=${details?.exitCode ?? 'n/a'}`);
    }
    refresh();
  });
  contents.on('destroyed', () => {
    tabsByContentsId.delete(contents.id);
    if (tabs.get(tab.id) === tab) closeTab(tab.id);
  });
  contents.on('will-prevent-unload', (event) => {
    if (quitting) event.preventDefault();
  });
  contents.on('page-favicon-updated', (_event, favicons) => {
    tab.favicon = Array.isArray(favicons) && favicons.length ? favicons[0] : '';
    rememberRecent(contents);
    refresh();
  });
  contents.on('context-menu', (_event, params) => {
    const template = [
      {
        label: '加进输入框',
        enabled: Boolean(params.selectionText),
        click: () => workbench.send('pilot-browser-quote', String(params.selectionText || '').slice(0, 4000))
      },
      { type: 'separator' },
      { label: '复制', role: 'copy', enabled: params.editFlags.canCopy },
      { label: '粘贴', role: 'paste', enabled: params.editFlags.canPaste }
    ];
    Menu.buildFromTemplate(template).popup();
  });
  contents.on('console-message', (details) => {
    const text = details?.message || '';
    if (!text) return;
    const entry = {
      level: details?.level || 'info',
      message: text,
      lineNumber: details?.lineNumber || 0,
      sourceId: details?.sourceId || ''
    };
    pushLog(tab.console, entry);
    if (shell && !shell.isDestroyed() && tab.id === activeId) {
      workbench.send('pilot-browser-log', { network: false, line: formatPageLogs([entry], 'console') });
    }
  });
  contents.setWindowOpenHandler(({ url }) => {
    if (!shell || shell.isDestroyed()) return { action: 'deny' };
    const next = userPageUrl(url);
    if (next) {
      try {
        createTab({
          url: next,
          sessionId: tab.agentControlled ? tab.sessionId : null,
          ownerSessionId: tab.ownerSessionId || tab.sessionId || null,
          openedBy: tab.agentControlled ? 'agent' : 'user',
          profileId: tab.profileId || activeProfileId
        });
      } catch { /* 窗口关闭期间忽略弹窗新建标签 */ }
    }
    return { action: 'deny' };
  });
  installWorkbenchKeys(contents);
  contents.on('before-input-event', (event, input) => {
    const action = browserTabShortcut(input, process.platform);
    if (!action) return;
    event.preventDefault();
    if (action === 'focus-address') {
      if (shell && !shell.isDestroyed() && !shell.webContents.isDestroyed()) {
        shell.webContents.focus();
      }
      workbench.send('pilot-browser-focus-address');
    } else if (action === 'new-tab') {
      if (shell && !shell.isDestroyed()) createTab({ url: null, sessionId: null });
    } else if (action === 'close-tab') {
      closeTab(tab.id);
    }
  });
}

function createTab({ url, sessionId, ownerSessionId = null, agentId = '', label = '', background = false, openedBy = '', profileId = '' }) {
  if (!shell || shell.isDestroyed()) throw new Error('窗口还没准备好');
  const id = randomBytes(8).toString('hex');
  const effectiveProfile = String(profileId || activeProfileId || 'default').trim().toLowerCase() || 'default';
  if (/^[a-z0-9_-]{1,32}$/.test(effectiveProfile)) knownProfiles.add(effectiveProfile);
  const tabSession = session.fromPartition(partitionName(workspace, effectiveProfile));
  const view = new WebContentsView({
    webPreferences: {
      session: tabSession,
      sandbox: true,
      contextIsolation: true,
      nodeIntegration: false,
      plugins: true
    }
  });
  const cleanUa = normalizeDesktopUserAgent(view.webContents.getUserAgent?.());
  if (cleanUa) {
    try { view.webContents.setUserAgent(cleanUa); } catch { /* 忽略不支持的环境 */ }
  }
  view.setBackgroundColor(themeController.current().chrome.backgroundColor);
  view.setVisible(false);
  // 隐藏标签也保留有效布局；0×0 会使首次截图与 DOM 可见性检查失败。
  view.setBounds({ x: 0, y: 0, width: 1280, height: 800 });
  const tab = {
    id, view, sessionId: sessionId || null,
    ownerSessionId: ownerSessionId || sessionId || null,
    agentId: agentId ? String(agentId) : '',
    label: label ? String(label) : '',
    openedBy: openedBy || (sessionId ? 'agent' : 'user'),
    profileId: effectiveProfile,
    bounds: latestStageBounds, detached: false, window: null,
    attached: false, cover: null, coverSeq: 0, emulated: null, covering: false,
    agentControlled: false, controlStatus: '',
    console: [], network: [], loadError: '', favicon: ''
  };
  tabs.set(id, tab);
  if (sessionId) sessionTabs.set(sessionId, id);
  hookPageSession(tabSession);
  wire(tab);
  const keepCurrent = Boolean(background && activeId && tabs.has(activeId));
  if (!keepCurrent) {
    activeId = id;
  }
  view.webContents.loadURL(`http://127.0.0.1:${controlPort}${markerPath(id)}`);
  if (url) {
    view.webContents.once('did-finish-load', () => {
      if (view.webContents.isDestroyed() || tabs.get(id) !== tab) return;
      const next = userPageUrl(url);
      if (next) view.webContents.loadURL(next);
    });
  }
  if (!keepCurrent) {
    place(tab);
  }
  broadcast();
  return tab;
}

function ensureTab(sessionId, options = {}) {
  if (!options.fresh) {
    const existingId = sessionId ? sessionTabs.get(sessionId) : null;
    const existing = existingId ? tabs.get(existingId) : null;
    if (existing) {
      if (existing.view.webContents.isDestroyed()) {
        closeTab(existing.id);
      } else {
        if (options.agentId && !existing.agentId) existing.agentId = String(options.agentId);
        if (options.label && !existing.label) existing.label = String(options.label);
        if (!options.background) {
          if (latestStageBounds) existing.bounds = latestStageBounds;
          activeId = existing.id;
          place(existing);
        }
        broadcast();
        return existing;
      }
    }
  }
  return createTab({
    url: options.url || null,
    sessionId: sessionId || null,
    ownerSessionId: options.ownerSessionId || sessionId || null,
    agentId: options.agentId || '',
    label: options.label || '',
    background: Boolean(options.background)
  });
}

function emulate(tab, width, height) {
  const contents = tab?.view.webContents;
  if (!contents || contents.isDestroyed()) return;
  if (!width || !height) {
    contents.disableDeviceEmulation?.();
    tab.emulated = null;
  } else {
    contents.enableDeviceEmulation?.({
      screenPosition: 'desktop',
      screenSize: { width, height },
      viewSize: { width, height },
      deviceScaleFactor: 0,
      scale: 1
    });
    tab.emulated = { width, height };
  }
  broadcast();
}

const elementPicker = createElementPicker();

function pickElement(tab) {
  return elementPicker.pick(tab);
}

function zoomBy(delta) {
  const contents = activeTab()?.view.webContents;
  if (!contents || contents.isDestroyed()) return;
  const next = Math.min(2, Math.max(0.5, (contents.getZoomFactor() || 1) + delta));
  contents.setZoomFactor(next);
}

function closeTab(id) {
  const tab = tabs.get(id);
  if (!tab) return;
  elementPicker.cancel(tab);
  tabs.delete(id);
  tab.agentControlled = false;
  tab.controlStatus = '';
  const contents = tab.view?.webContents;
  const alive = Boolean(contents && !contents.isDestroyed());
  if (alive) {
    tabsByContentsId.delete(contents.id);
    restoreShellFocusIfLost(contents);
  }
  if (tab.sessionId && sessionTabs.get(tab.sessionId) === id) {
    const fallback = [...tabs.values()].find((item) => item.sessionId === tab.sessionId && item.view?.webContents && !item.view.webContents.isDestroyed());
    if (fallback) sessionTabs.set(tab.sessionId, fallback.id);
    else sessionTabs.delete(tab.sessionId);
  }
  if (tab.detached && tab.window && !tab.window.isDestroyed()) {
    tab.window.close();
  } else if (tab.attached && shell && !shell.isDestroyed()) {
    try { shell.contentView.removeChildView(tab.view); } catch { /* 视图已移除 */ }
    tab.attached = false;
  }
  if (alive) {
    try { contents.close(); } catch { /* 已关闭 */ }
  }
  if (activeId === id) {
    const next = [...tabs.values()].find((item) => item.view?.webContents && !item.view.webContents.isDestroyed()) || null;
    activeId = next ? next.id : null;
    if (next && latestStageBounds) next.bounds = latestStageBounds;
  }
  place(activeTab());
  broadcast();
}

function selectTab(id) {
  const tab = tabs.get(id);
  if (!tab || tab.view.webContents.isDestroyed()) return;
  if (latestStageBounds) tab.bounds = latestStageBounds;
  activeId = id;
  place(tab);
  broadcast();
}

function detachActive() {
  const tab = activeTab();
  if (!tab || tab.detached || !shell || tab.view.webContents.isDestroyed()) return;
  restoreShellFocusIfLost(tab.view.webContents);
  if (tab.attached) {
    try { shell.contentView.removeChildView(tab.view); } catch { /* 已移除 */ }
    tab.attached = false;
  }
  tab.cover = null;
  const win = new BrowserWindow({
    width: 1100,
    height: 760,
    title: 'Pilot 浏览器',
    backgroundColor: themeController.current().chrome.backgroundColor
  });
  tab.detached = true;
  tab.window = win;
  win.contentView.addChildView(tab.view);
  const fit = () => {
    if (win.isDestroyed() || tab.view.webContents.isDestroyed()) return;
    const [width, height] = win.getContentSize();
    tab.view.setBounds({ x: 0, y: 0, width, height });
    tab.view.setVisible(true);
  };
  fit();
  win.on('resize', fit);
  win.on('closed', () => {
    tab.detached = false;
    tab.window = null;
    try {
      if (!win.isDestroyed()) win.contentView.removeChildView(tab.view);
    } catch { /* 忽略 */ }
    if (tabs.get(tab.id) === tab && !tab.view.webContents.isDestroyed()) {
      if (tab.id === activeId && latestStageBounds) tab.bounds = latestStageBounds;
      place(tab);
    }
    broadcast();
  });
  broadcast();
}

function resolveControlTargets(body) {
  const selected = body?.tabId ? [tabs.get(body.tabId)]
    : body?.sessionId ? [...tabs.values()].filter((tab) => tab.sessionId === body.sessionId)
      : [activeTab()];
  return selected.filter((tab) => Boolean(tab && tab.view?.webContents && !tab.view.webContents.isDestroyed()));
}

let controlPort = 0;
let controlServer = null;
let controlReady = null;

async function startControl() {
  controlPort = await startBrowserControl(token, {
    state,
    open(body) {
      const tab = ensureTab(body.sessionId || null, {
        fresh: Boolean(body.fresh),
        url: body.url || null,
        ownerSessionId: body.ownerSessionId || body.sessionId || null,
        agentId: body.agentId || '',
        label: body.label || '',
        background: Boolean(body.background)
      });
      const targetId = tab.view.webContents.isDestroyed() ? '' : tab.view.webContents.getOrCreateDevToolsTargetId();
      return { tabId: tab.id, targetId, tabs: state().tabs };
    },
    select(body) {
      const tabId = typeof body?.tabId === 'string' ? body.tabId : '';
      const tab = tabId ? tabs.get(tabId) : null;
      if (!tab || tab.view.webContents.isDestroyed()) return null;
      selectTab(tabId);
      if (tab.sessionId) sessionTabs.set(tab.sessionId, tab.id);
      return state();
    },
    close(body) {
      const tabId = typeof body?.tabId === 'string' ? body.tabId : '';
      if (!tabId || !tabs.has(tabId)) return null;
      closeTab(tabId);
      return state();
    },
    emulate(body) {
      const targets = resolveControlTargets(body);
      if (!targets.length) return null;
      for (const tab of targets) emulate(tab, Number(body.width) || 0, Number(body.height) || 0);
      return { ok: true, emulated: targets[0].emulated || null };
    },
    control(body) {
      const targets = resolveControlTargets(body);
      if (!targets.length) return null;
      const active = Boolean(body.agentControlled);
      const status = active ? String(body.controlStatus || '') : '';
      for (const tab of targets) {
        tab.agentControlled = active;
        tab.controlStatus = status;
      }
      broadcast();
      return { ok: true, agentControlled: active, controlStatus: status };
    },
    async clipboardRead() {
      if (typeof clipboard.readImage === 'function') {
        const img = clipboard.readImage();
        return {
          text: String(clipboard.readText?.() || ''),
          html: String(clipboard.readHTML?.() || ''),
          rtf: String(clipboard.readRTF?.() || ''),
          imagePng: img && !img.isEmpty() ? img.toPNG().toString('base64') : ''
        };
      }
      const out = { text: '', html: '', rtf: '', imagePng: '' };
      try {
        const items = await clipboard.read();
        for (const item of Array.isArray(items) ? items : []) {
          const types = Array.isArray(item?.types) ? item.types : [];
          if (!out.text && types.includes('text/plain')) {
            out.text = await (await item.getType('text/plain')).text();
          }
          if (!out.html && types.includes('text/html')) {
            out.html = await (await item.getType('text/html')).text();
          }
          if (!out.rtf && types.includes('text/rtf')) {
            out.rtf = await (await item.getType('text/rtf')).text();
          }
          if (!out.imagePng && types.includes('image/png')) {
            const buf = Buffer.from(await (await item.getType('image/png')).arrayBuffer());
            if (buf.length > 0) out.imagePng = buf.toString('base64');
          }
        }
      } catch (clipboardError) {
        recordDiagnosticEvent('clipboard-read-fallback', clipboardError?.message || String(clipboardError));
      }
      if (!out.text && typeof clipboard.readText === 'function') {
        try { out.text = String((await clipboard.readText()) || ''); } catch (textError) { recordDiagnosticEvent('clipboard-text-failed', textError?.message || String(textError)); }
      }
      return out;
    },
    async clipboardWrite(body) {
      const text = typeof body?.text === 'string' ? body.text : '';
      const html = typeof body?.html === 'string' ? body.html : '';
      if (typeof clipboard.readImage === 'function') {
        const payload = {};
        if (text) payload.text = text;
        if (html) payload.html = html;
        clipboard.write(payload);
        return { ok: true };
      }
      const entries = {};
      if (text) entries['text/plain'] = new Blob([text], { type: 'text/plain' });
      if (html) entries['text/html'] = new Blob([html], { type: 'text/html' });
      if (Object.keys(entries).length === 0) clipboard.clear();
      else if (typeof ClipboardItem === 'function') await clipboard.write([new ClipboardItem(entries)]);
      else if (text) await clipboard.writeText(text);
      return { ok: true };
    },
    async clipboardRestore(body) {
      const text = typeof body?.text === 'string' ? body.text : '';
      const html = typeof body?.html === 'string' ? body.html : '';
      const rtf = typeof body?.rtf === 'string' ? body.rtf : '';
      const imagePng = typeof body?.imagePng === 'string' ? body.imagePng : '';
      if (typeof clipboard.readImage === 'function') {
        const payload = {};
        if (text) payload.text = text;
        if (html) payload.html = html;
        if (rtf) payload.rtf = rtf;
        if (imagePng) {
          try { payload.image = nativeImage.createFromBuffer(Buffer.from(imagePng, 'base64')); } catch (imgError) { recordDiagnosticEvent('clipboard-image-invalid', imgError?.message || String(imgError)); }
        }
        if (Object.keys(payload).length === 0) clipboard.clear();
        else clipboard.write(payload);
        return { ok: true };
      }
      const entries = {};
      if (text) entries['text/plain'] = new Blob([text], { type: 'text/plain' });
      if (html) entries['text/html'] = new Blob([html], { type: 'text/html' });
      if (rtf) entries['text/rtf'] = new Blob([rtf], { type: 'text/rtf' });
      if (imagePng) {
        try { entries['image/png'] = new Blob([Buffer.from(imagePng, 'base64')], { type: 'image/png' }); } catch (imgError) { recordDiagnosticEvent('clipboard-image-invalid', imgError?.message || String(imgError)); }
      }
      if (Object.keys(entries).length === 0) clipboard.clear();
      else if (typeof ClipboardItem === 'function') await clipboard.write([new ClipboardItem(entries)]);
      else if (text) await clipboard.writeText(text);
      return { ok: true };
    },
    profiles() {
      return { activeProfileId, profiles: [...knownProfiles] };
    },
    selectProfile(body) {
      const next = String(body?.profileId || 'default').trim().toLowerCase();
      if (!/^[a-z0-9_-]{1,32}$/.test(next)) throw Object.assign(new Error('档案名仅支持 1-32 位字母数字下划线或连字符'), { statusCode: 400 });
      activeProfileId = next;
      knownProfiles.add(next);
      broadcast();
      return { ok: true, activeProfileId, profiles: [...knownProfiles] };
    }
  }, {
    onServer: (server) => { controlServer = server; }
  });
  startup.mark('controlServerReady');
}

async function ensureControlPort() {
  if (!controlPort && controlReady) await controlReady;
  if (!controlPort) throw new Error('本地浏览器控制口尚未就绪');
}

async function writeEndpoint() {
  endpointFile = defaultEndpointFile();
  const payload = JSON.stringify({
    pid: process.pid,
    // 进程启动时刻：后端据此识别「PID 被系统复用」的残留端点，避免误判窗口已开。
    startMillis: Math.round(Date.now() - process.uptime() * 1000),
    cdpPort,
    controlPort,
    token,
    host: hostname()
  });
  await writeFileAtomic(endpointFile, payload, { mode: 0o600, dirMode: 0o700 });
  startup.mark('endpointWritten');
}

function clearEndpoint() {
  if (!endpointFile) return;
  try {
    if (JSON.parse(readFileSync(endpointFile, 'utf8')).pid === process.pid) rmSync(endpointFile, { force: true });
  } catch (error) {
    if (error.code !== 'ENOENT') process.stderr.write(`endpoint cleanup skipped: ${error.message}\n`);
  }
}

const tabActions = {
  ensure: async sessionId => { await Promise.all([ensureControlPort(), recentsPromise]); return ensureTab(sessionId || null); },
  new: async () => { await Promise.all([ensureControlPort(), recentsPromise]); return createTab({ url: null, sessionId: null }); },
  close: closeTab,
  select: selectTab,
  detach: detachActive,
  'reset-emulation': () => emulate(activeTab(), 0, 0)
};
for (const [name, action] of Object.entries(tabActions)) {
  workbench.handle('pilot-browser-' + name, async (_event, input) => {
    await action(input);
    return state();
  });
}
workbench.handle('pilot-browser-remove-recent', async (_event, url) => {
  await recentsPromise;
  const target = typeof url === 'string' ? url.trim() : '';
  if (!target) return { ok: false, error: '地址无效', ...state() };
  const { items, removed } = removeRecentByUrl(recents, target);
  recentsMutated = true;
  if (removed) {
    recents.splice(0, recents.length, ...items);
    await saveRecents();
  }
  broadcast();
  return { ok: true, ...state() };
});
workbench.handle('pilot-browser-clear-recents', async () => {
  await recentsPromise;
  recentsMutated = true;
  if (recents.length > 0) {
    recents.length = 0;
    await saveRecents();
  }
  broadcast();
  return { ok: true, ...state() };
});
workbench.handle('pilot-browser-navigate', async (_event, url) => {
  await Promise.all([ensureControlPort(), recentsPromise]);
  let tab = activeTab();
  if (!tab || tab.view.webContents.isDestroyed()) tab = createTab({ url: null, sessionId: null });
  const next = userPageUrl(url);
  if (!next) return { ok: false, error: '地址无效' };
  tab.view.webContents.loadURL(next);
  return { ok: true, url: next };
});
workbench.handle('pilot-browser-go', (_event, action) => {
  const contents = activeTab()?.view.webContents;
  if (!contents || contents.isDestroyed()) return { ok: false };
  const history = contents.navigationHistory;
  if (action === 'back') history.goBack();
  else if (action === 'forward') history.goForward();
  else if (action === 'reload') contents.reload();
  else if (action === 'stop') contents.stop();
  return { ok: true };
});
workbench.handle('pilot-browser-menu', (event) => new Promise((resolve) => {
  let settled = false;
  const finish = (action) => {
    if (settled) return;
    settled = true;
    resolve(action);
  };
  if (!shell || shell.isDestroyed()) {
    finish('');
    return;
  }
  const tab = activeTab();
  const contents = tab?.view?.webContents;
  const hasUserPage = Boolean(contents && !contents.isDestroyed() && !isBlankOrMarkerUrl(contents.getURL()));
  const choose = (action, effect) => { if (!workbench.trusted(event)) return finish(''); effect?.(); finish(action); };
  const profileLabel = (id) => (id === 'default' ? '默认档案' : id === 'work' ? '工作档案' : id === 'personal' ? '个人档案' : id);
  const profileItems = [...new Set(['default', 'work', 'personal', ...knownProfiles])].map((id) => ({
    label: profileLabel(id),
    type: 'radio',
    checked: activeProfileId === id,
    click: () => choose('profile', () => {
      activeProfileId = id;
      knownProfiles.add(id);
      broadcast();
    })
  }));
  const menu = Menu.buildFromTemplate([
    { label: '页内查找', enabled: hasUserPage, click: () => choose('find') },
    { label: '放大', click: () => choose('zoom', () => zoomBy(0.1)) },
    { label: '缩小', click: () => choose('zoom', () => zoomBy(-0.1)) },
    {
      label: '实际大小',
      click: () => choose('zoom', () => {
        const current = activeTab()?.view?.webContents;
        if (current && !current.isDestroyed()) zoomBy(1 - (current.getZoomFactor() || 1));
      })
    },
    { type: 'separator' },
    { label: `登录档案（${profileLabel(activeProfileId)}）`, submenu: profileItems },
    { label: '选择页面元素', enabled: hasUserPage, click: () => choose('pick') },
    { label: '在独立窗口打开', enabled: hasUserPage && !tab?.detached, click: () => choose('detach', detachActive) },
    {
      label: '开发工具',
      enabled: hasUserPage,
      click: () => choose('devtools', () => {
        const current = activeTab()?.view?.webContents;
        if (current && !current.isDestroyed()) current.openDevTools({ mode: 'detach' });
      })
    },
    { type: 'separator' },
    { label: '页面控制台', click: () => choose('console') },
    { label: '网络记录', click: () => choose('network') }
  ]);
  menu.popup({ window: shell, callback: () => finish('') });
}));
workbench.handle('pilot-browser-find', (_event, text) => {
  const contents = activeTab()?.view.webContents;
  if (!contents || contents.isDestroyed()) return { ok: false };
  const query = String(text || '');
  if (!query) {
    contents.stopFindInPage('clearSelection');
    return { ok: true };
  }
  contents.findInPage(query);
  return { ok: true };
});
workbench.handle('pilot-browser-logs', (_event, network) => {
  const tab = activeTab();
  if (!tab) return { ok: false, text: network ? '没有网络记录' : '没有控制台记录' };
  return { ok: true, text: formatPageLogs(network ? tab.network : tab.console, network ? 'network' : 'console') };
});
workbench.handle('pilot-browser-devtools', () => {
  const contents = activeTab()?.view?.webContents;
  if (!contents || contents.isDestroyed()) return { ok: false };
  contents.openDevTools({ mode: 'detach' });
  return { ok: true };
});
workbench.handle('pilot-browser-pick', () => {
  const tab = activeTab();
  const contents = tab?.view?.webContents;
  if (!tab || !contents || contents.isDestroyed() || isBlankOrMarkerUrl(contents.getURL())) {
    return { ok: false, error: '没有打开的页面' };
  }
  return pickElement(tab);
});
workbench.on('pilot-browser-bounds', (_event, bounds) => {
  if (!shell || shell.isDestroyed()) return;
  const zoom = shell.webContents.getZoomFactor() || 1;
  const contentSize = shellContentSize();
  const clamped = clampStageBounds({
    x: Number(bounds?.x) * zoom,
    y: Number(bounds?.y) * zoom,
    width: Number(bounds?.width) * zoom,
    height: Number(bounds?.height) * zoom,
    visible: bounds?.visible
  }, contentSize.width, contentSize.height);
  latestStageBounds = clamped;
  const tab = activeTab();
  if (!tab) return;
  tab.bounds = clamped;
  place(tab);
});
workbench.on('pilot-browser-workspace', (_event, value) => {
  workspace = String(value || '');
});
workbench.handle('pilot-browser-select-profile', (_event, profileId) => {
  const next = String(profileId || 'default').trim().toLowerCase();
  if (!/^[a-z0-9_-]{1,32}$/.test(next)) {
    return { ok: false, error: '档案名仅支持 1-32 位字母数字下划线或连字符' };
  }
  activeProfileId = next;
  knownProfiles.add(next);
  broadcast();
  return { ok: true, activeProfileId, profiles: [...knownProfiles] };
});

function appIconFile() {
  // Windows 的标题栏/任务栏对 ICO 的多尺寸支持最好；PNG 在部分 Windows 版本会退回 exe 图标。
  if (process.platform === 'win32') {
    const ico = join(here, 'assets', 'icon.ico');
    if (existsSync(ico)) return ico;
  }
  return join(here, 'assets', 'icon.png');
}

function appIcon() {
  // PNG 在三大平台都能被 nativeImage 稳定解码；ICO 只作为 Windows 的兜底。
  const png = join(here, 'assets', 'icon.png');
  const file = existsSync(png) ? png : appIconFile();
  if (!existsSync(file)) return undefined;
  const image = nativeImage.createFromPath(file);
  return image.isEmpty() ? undefined : image;
}

let workbenchReady = false;
let recoveryNonce = '';
let offlineReconnector = null;
let unresponsiveTimer = null;
let crashReloadTimer = null;
let unresponsiveDialogOpen = false;
let lastUnresponsivePromptAt = 0;
let exportingDiagnostics = false;
const crashPolicy = createCrashRecoveryPolicy();

function reconnectWorkbench() {
  if (!shell || shell.isDestroyed()) return;
  recoveryNonce = '';
  recordDiagnosticEvent('workbench-reconnect', origin);
  shell.loadURL(workbenchUrl).catch(() => {});
}

function dispatchWorkbenchCommand(command) {
  if (!shell || shell.isDestroyed()) return;
  if (command === 'reconnect') return reconnectWorkbench();
  if (command === 'force-reload') {
    if (workbench.current()) shell.webContents.reloadIgnoringCache();
    else reconnectWorkbench();
    return;
  }
  if (workbenchReady && workbench.current()) workbench.send('pilot-workbench-command', command);
  else if (!workbench.current()) shell.loadURL(workbenchUrl).catch(() => {});
  else shell.webContents.reloadIgnoringCache();
}
function installWorkbenchKeys(contents) {
  contents.on('before-input-event', (event, input) => {
    // 合成输入与长按也拦住默认菜单动作，避免绕过草稿保护反复重载。
    const command = workbenchShortcut({ ...input, isComposing: false, isAutoRepeat: false });
    if (command) {
      event.preventDefault();
      if (!input.isComposing && !input.isAutoRepeat) dispatchWorkbenchCommand(command);
    }
  });
}

async function openMobileConnection() {
  if (!shell || shell.isDestroyed()) throw new Error('请先打开 Pilot 工作台');
  focusMainShell();
  if (!workbench.send('pilot-mobile-open')) throw new Error('请先连接 Pilot 工作台，再打开手机连接');
}

function showRecoveryPage(kind, detail = '') {
  if (!shell || shell.isDestroyed() || smoke) return;
  recoveryNonce = randomBytes(16).toString('hex');
  const safeDetail = detail ? sanitizeDesktopText(detail, currentScrubOptions()) : '';
  const html = offlinePage(workbenchUrl, {
    kind,
    detail: safeDetail,
    exportActionUrl: buildRecoveryExportUrl(recoveryNonce)
  });
  shell.webContents.loadURL(`data:text/html;charset=utf-8,${encodeURIComponent(html)}`).catch(() => {});
}

function collectDiagnosticsSnapshot(options = {}) {
  const sessionId = typeof options?.sessionId === 'string' && /^[A-Za-z0-9_-]{1,128}$/.test(options.sessionId.trim())
    ? options.sessionId.trim()
    : '';
  const serverExportUrl = sessionId
    ? `${origin}/api/diagnostics/export?sessionId=${encodeURIComponent(sessionId)}`
    : `${origin}/api/diagnostics/export`;
  const primaryDisplay = screen.getPrimaryDisplay?.() || null;
  const displays = (screen.getAllDisplays?.() || []).map((d) => ({
    ...d,
    primary: Boolean(primaryDisplay && d.id === primaryDisplay.id)
  }));
  const currentTab = activeTab();
  const activeTabLogs = currentTab ? {
    console: formatPageLogs(currentTab.console.slice(-50), 'console'),
    network: formatPageLogs(currentTab.network.slice(-50), 'network')
  } : null;
  let windowState = null;
  if (shell && !shell.isDestroyed()) {
    const currentUrl = shell.webContents.getURL() || '';
    windowState = {
      bounds: shell.getBounds(),
      normalBounds: typeof shell.getNormalBounds === 'function' ? shell.getNormalBounds() : null,
      visible: shell.isVisible(),
      focused: shell.isFocused(),
      minimized: shell.isMinimized(),
      maximized: shell.isMaximized(),
      fullScreen: shell.isFullScreen(),
      zoomFactor: shell.webContents.getZoomFactor?.() || 1,
      crashed: shell.webContents.isCrashed?.() || false,
      workbenchReady,
      url: currentUrl.startsWith('data:') ? 'data:text/html (recovery)' : sanitizeDiagnosticUrl(currentUrl)
    };
  }
  return buildDesktopDiagnosticSnapshot({
    appVersion: app.getVersion(),
    platform: process.platform,
    arch: process.arch,
    osRelease: osRelease(),
    memoryUsage: process.memoryUsage(),
    workbenchOrigin: origin,
    startupTiming: startup.snapshot(),
    windowState,
    displays,
    runtimeStatus: { ...runtimeStatus, trayAvailable: Boolean(tray), powerAwakeActive: powerAwake.isActive() },
    ports: { cdpPort: cdpDisabled ? null : cdpPort, controlPort },
    tabs: [...tabs.values()].map((tab) => ({
      id: tab.id,
      title: tabTitle(tab),
      url: sanitizeDiagnosticUrl(tab.view.webContents.isDestroyed() ? '' : tab.view.webContents.getURL()),
      loading: !tab.view.webContents.isDestroyed() && tab.view.webContents.isLoading(),
      detached: Boolean(tab.detached),
      agentControlled: Boolean(tab.agentControlled),
      loadError: tab.loadError || ''
    })),
    events: diagnosticEvents,
    activeTabLogs,
    launchLogPath: join(browserHome(), 'desktop-launch.log'),
    serverExportUrl,
    scrubOptions: currentScrubOptions()
  });
}

async function runDiagnosticsExportFromShell() {
  if (exportingDiagnostics) return { ok: false, error: '已有诊断导出任务正在进行' };
  exportingDiagnostics = true;
  try {
    return await exportDesktopDiagnostics({
      showSaveDialog: (opts) => dialog.showSaveDialog(shell && !shell.isDestroyed() ? shell : undefined, opts),
      buildSnapshot: () => collectDiagnosticsSnapshot()
    });
  } catch (error) {
    const message = sanitizeDesktopText(error?.message || error, currentScrubOptions());
    recordDiagnosticEvent('diagnostics-export-failed', message);
    if (!smoke && app.isReady()) {
      try { dialog.showErrorBox('导出诊断快照失败', message); } catch { /* 忽略弹窗异常 */ }
    }
    return { ok: false, error: message };
  } finally {
    exportingDiagnostics = false;
  }
}

workbench.on('pilot-workbench-ready', () => {
  workbenchReady = true;
  startup.mark('firstScreenReady');
  if (process.env.PILOT_DESKTOP_PERF_LOG === '1') {
    process.stderr.write(`[pilot-startup] ${JSON.stringify(startup.snapshot())}\n`);
  }
});
workbench.handle('pilot-workbench-reload', () => {
  shell.webContents.reloadIgnoringCache();
  return { ok: true };
});

workbench.handle('pilot-mobile-open', async () => {
  await openMobileConnection();
  return { ok: true };
});

workbench.handle('pilot-mobile-copy', async (_event, code) => {
  if (typeof code !== 'string' || !/^pilot:\/\/pair\/[A-Za-z0-9_-]{20,8192}$/.test(code)) {
    return { ok: false };
  }
  try {
    // 只写入用户选择的配对码，不向页面开放系统剪贴板读取能力。
    clipboard.writeText(code);
    return { ok: true };
  } catch { return { ok: false }; }
});

// workbench.handle 在打开弹框前和返回后都检查主窗口、主框架与 origin。
workbench.handle('pilot:save-session-markdown', (event, name, text) => saveSessionMarkdown(name, text, async options => {
  const result = await dialog.showSaveDialog(shell, options);
  if (!workbench.trusted(event)) throw new Error('工作台已关闭或切换，请重新导出。');
  return result;
}));
workbench.handle('pilot:export-diagnostics', async (event, options) => {
  if (exportingDiagnostics) return { ok: false, error: '已有诊断导出任务正在进行' };
  exportingDiagnostics = true;
  try {
    return await exportDesktopDiagnostics({
      showSaveDialog: async dialogOpts => {
        const result = await dialog.showSaveDialog(shell, dialogOpts);
        if (!workbench.trusted(event)) throw new Error('工作台已关闭或切换，请重新导出。');
        return result;
      },
      buildSnapshot: () => collectDiagnosticsSnapshot(options)
    });
  } catch (error) {
    throw new Error(sanitizeDesktopText(error?.message || error, currentScrubOptions()));
  } finally {
    exportingDiagnostics = false;
  }
});
workbench.handle('pilot:startup-metrics', () => ({ ok: true, timing: startup.snapshot() }));
workbench.handle('pilot:select-directories', () => selectProjectDirectories({ origin, parent: shell, dialog }));
workbench.handle('pilot:read-clipboard-files', (_event, limits) => readClipboardFiles(limits, { clipboard }));

let alerts = null;
let tray = null;
let quitting = false;
let activeShortcut = '';
const runtimeStatus = {
  runningCount: 0,
  pendingCount: 0,
  dndActive: false,
  keepAwake: false,
  minimizeToTray: false
};
const powerAwake = createPowerAwakeController({ powerSaveBlocker });

function windowBoundsFile() {
  return join(stateDir(), 'window-bounds.json');
}

function themePreferenceFile() {
  return join(stateDir(), 'theme-pref.json');
}

const windowStateStore = smoke ? null : createWindowStateStore({
  filePath: windowBoundsFile(),
  legacyFilePath: join(browserHome(), 'window-bounds.json')
});

async function loadSavedThemeModeAsync() {
  if (smoke) return 'light';
  for (const file of [themePreferenceFile(), join(browserHome(), 'theme-pref.json')]) {
    try {
      const parsed = JSON.parse(await readFile(file, 'utf8'));
      const mode = String(parsed?.themeMode || '').trim().toLowerCase();
      if (['light', 'dark', 'system'].includes(mode)) return mode;
    } catch {
      // 无旧主题配置
    }
  }
  return 'light';
}

// 与 Chromium 启动并行预读磁盘偏好，避免在 whenReady 后阻塞主线程同步读盘。
const savedBoundsPromise = smoke ? Promise.resolve(null) : windowStateStore.load();
const savedThemePromise = loadSavedThemeModeAsync();
const recentsPromise = loadRecentsAsync();

function syncNativeWindowTheme({ theme, chrome }) {
  const bg = chrome.backgroundColor;
  if (shell && !shell.isDestroyed()) {
    try { shell.setBackgroundColor(bg); } catch { /* 忽略 */ }
    if (process.platform === 'win32' && chrome.titleBarOverlay && typeof shell.setTitleBarOverlay === 'function') {
      try { shell.setTitleBarOverlay(chrome.titleBarOverlay); } catch { /* 忽略 */ }
    }
  }
  for (const tab of tabs.values()) {
    if (tab.view && !tab.view.webContents?.isDestroyed?.()) {
      try { tab.view.setBackgroundColor(bg); } catch { /* 忽略 */ }
    }
    if (tab.detached && tab.window && !tab.window.isDestroyed()) {
      try { tab.window.setBackgroundColor(bg); } catch { /* 忽略 */ }
    }
  }
  alerts?.setTheme?.(theme);
}

const themeController = createThemeSyncController({
  nativeTheme,
  platform: process.platform,
  smoke,
  onApply: syncNativeWindowTheme
});

function applyDesktopTheme(themeMode, persist = true) {
  const { themeMode: normalized, dark } = themeController.apply(themeMode);
  if (persist && !smoke) {
    void writeJsonAtomic(themePreferenceFile(), { themeMode: normalized }).catch(() => {
      /* 持久化主题失败不影响主流程 */
    });
  }
  return { ok: true, themeMode: normalized, dark };
}

function scheduleSaveBounds() {
  if (smoke || !windowStateStore || !shell || shell.isDestroyed()) return;
  windowStateStore.scheduleSave(shell);
}

function ensureWindowOnScreen() {
  if (smoke || !shell || shell.isDestroyed() || shell.isMinimized() || shell.isMaximized() || shell.isFullScreen()) return;
  const current = shell.getBounds();
  const normalized = normalizeWindowBounds(
    { ...current, isMaximized: false },
    screen.getAllDisplays?.() || [],
    DEFAULT_WINDOW_BOUNDS,
    screen.getPrimaryDisplay?.() || null
  );
  if (normalized.x !== current.x || normalized.y !== current.y
    || normalized.width !== current.width || normalized.height !== current.height) {
    shell.setBounds({ x: normalized.x, y: normalized.y, width: normalized.width, height: normalized.height });
  }
}

function focusMainShell() {
  if (!shell || shell.isDestroyed()) return;
  if (shell.isMinimized()) shell.restore();
  shell.show();
  shell.focus();
}

function refreshTrayMenu() {
  if (!tray || tray.isDestroyed?.()) return;
  tray.setToolTip(formatTrayStatus(runtimeStatus, { separator: ' / ', prefix: 'Pilot · ', idle: 'Pilot 工作台' }));
  const template = buildTrayMenuTemplate({
    runningCount: runtimeStatus.runningCount,
    pendingCount: runtimeStatus.pendingCount,
    dndActive: runtimeStatus.dndActive,
    keepAwake: runtimeStatus.keepAwake,
    windowVisible: Boolean(shell && !shell.isDestroyed() && shell.isVisible()),
    handlers: {
      toggleWindow: () => {
        if (!shell || shell.isDestroyed()) return;
        if (shell.isVisible() && !shell.isMinimized()) shell.hide();
        else focusMainShell();
        refreshTrayMenu();
      },
      focusPending: () => {
        focusMainShell();
        dispatchWorkbenchCommand('focus-pending');
      },
      newTask: () => {
        focusMainShell();
        dispatchWorkbenchCommand('new-session');
      },
      toggleDnd: () => {
        workbench.send('pilot-desktop-pref-action', 'toggle-dnd');
      },
      toggleKeepAwake: () => {
        workbench.send('pilot-desktop-pref-action', 'toggle-keep-awake');
      },
      exportDiagnostics: () => {
        void runDiagnosticsExportFromShell();
      },
      quit: () => {
        quitting = true;
        app.quit();
      }
    }
  });
  tray.setContextMenu(Menu.buildFromTemplate(template));
}

for (const [channel, method] of [
  ['pilot:alert-show', 'show'],
  ['pilot:alert-dismiss', 'dismiss'],
  ['pilot:notify-show', 'showNativeNotification'],
  ['pilot:window-attention', 'setWindowAttention'],
  ['pilot:window-focus', 'focusMainWindow']
]) {
  workbench.handle(channel, (_event, payload) => alerts ? alerts[method](payload) : { ok: false });
}
workbench.handle('pilot:desktop-runtime-sync', (_event, payload) => {
  if (payload && typeof payload === 'object') {
    runtimeStatus.runningCount = Math.max(0, Number(payload.runningCount) || 0);
    runtimeStatus.pendingCount = Math.max(0, Number(payload.pendingCount) || 0);
    runtimeStatus.dndActive = Boolean(payload.dndActive);
    runtimeStatus.keepAwake = Boolean(payload.keepAwake);
    runtimeStatus.minimizeToTray = Boolean(payload.minimizeToTray);
    powerAwake.update({ keepAwake: runtimeStatus.keepAwake, runningCount: runtimeStatus.runningCount });
    refreshTrayMenu();
  }
  return { ok: true };
});
workbench.handle('pilot:theme-sync', (_event, themeMode) => applyDesktopTheme(themeMode, true));
workbench.handle('pilot:desktop-shortcut-set', (_event, accelerator) => {
  const next = String(accelerator ?? '').trim().slice(0, 64);
  if (activeShortcut) {
    try { globalShortcut.unregister(activeShortcut); } catch { /* 忽略注销异常 */ }
    activeShortcut = '';
  }
  if (!next) return { ok: true, accelerator: '' };
  try {
    const ok = globalShortcut.register(next, () => {
      focusMainShell();
      dispatchWorkbenchCommand('focus-composer');
    });
    if (!ok) {
      return { ok: false, accelerator: '', error: `快捷键「${next}」已被系统或其他应用占用，请更换组合键。` };
    }
    activeShortcut = next;
    return { ok: true, accelerator: activeShortcut };
  } catch (error) {
    return { ok: false, accelerator: '', error: `快捷键格式不受支持或被桌面环境拦截：${error?.message || error}` };
  }
});

function alertOn(channel, handler) {
  ipcMain.on(channel, (event, payload) => {
    const contents = alerts?.webContents();
    if (contents && event.sender === contents) handler(payload);
  });
}
alertOn('pilot-alert-act', (payload) => alerts.handleAlertAct(payload));
alertOn('pilot-alert-resize', (height) => alerts.handleAlertResize(height));

function installMenu() {
  if (smoke) return;
  const template = buildApplicationMenuTemplate({
    platform: process.platform,
    actions: {
      dispatchWorkbench: dispatchWorkbenchCommand,
      reconnect: reconnectWorkbench,
      exportDiagnostics: () => { void runDiagnosticsExportFromShell(); },
      openMobile: async () => {
        try { await openMobileConnection(); }
        catch (error) { dialog.showErrorBox('无法连接手机', error.message); }
      },
      toggleDevTools: () => {
        if (shell && !shell.isDestroyed()) shell.webContents.toggleDevTools();
      },
      showAbout: () => {
        if (typeof app.showAboutPanel === 'function') app.showAboutPanel();
        else dialog.showMessageBox(shell || undefined, { type: 'info', title: '关于 Pilot', message: `Pilot ${app.getVersion()}` });
      }
    }
  });
  Menu.setApplicationMenu(Menu.buildFromTemplate(template));
}

/**
 * Windows 直接从 electron.exe 启动时，任务栏会沿用 Electron 的图标；存在品牌壳 Pilot.exe 时切换过去。
 * 只切一次（环境变量防循环），且不影响 smoke/测试与已由 Pilot.exe 启动的场景。
 */
function relaunchBrandedHost() {
  const branded = brandedExecutableFor(process.execPath, {
    platform: process.platform, exists: existsSync, smoke, env: process.env
  });
  if (!branded) return false;
  process.env.PILOT_DESKTOP_RELAUNCHED = '1';
  app.relaunch({ execPath: branded, args: process.argv.slice(1) });
  app.exit(0);
  return true;
}

const shutdownCoordinator = createShutdownCoordinator({
  timeoutMs: 3000,
  onError: (name, error) => {
    process.stderr.write(`shutdown step ${name || 'unknown'} failed: ${error?.message || error}\n`);
  },
  onForceExit: () => {
    clearEndpoint();
    app.exit(0);
  },
  steps: [
    {
      name: 'flush-window-state',
      run: async () => {
        if (!smoke && windowStateStore) await windowStateStore.flush(shell);
      }
    },
    {
      name: 'stop-timers-and-reconnector',
      run: () => {
        if (unresponsiveTimer) { clearTimeout(unresponsiveTimer); unresponsiveTimer = null; }
        if (crashReloadTimer) { clearTimeout(crashReloadTimer); crashReloadTimer = null; }
        offlineReconnector?.stop();
        offlineReconnector = null;
      }
    },
    {
      name: 'release-shell-resources',
      run: () => {
        themeController.destroy();
        elementPicker.cancelAll();
        powerAwake.destroy();
        try { globalShortcut.unregisterAll(); } catch { /* 忽略 */ }
        tray?.destroy?.();
        tray = null;
        alerts?.destroy();
        alerts = null;
      }
    },
    {
      name: 'close-browser-tabs',
      run: () => {
        for (const tab of [...tabs.values()]) {
          try {
            if (tab.detached && tab.window && !tab.window.isDestroyed()) tab.window.destroy();
            if (tab.view?.webContents && !tab.view.webContents.isDestroyed()) tab.view.webContents.close();
          } catch { /* 忽略关闭中的标签异常 */ }
        }
        tabs.clear();
        sessionTabs.clear();
        tabsByContentsId.clear();
      }
    },
    {
      name: 'close-control-server',
      run: async () => {
        const srv = controlServer;
        controlServer = null;
        if (!srv) return;
        srv.closeAllConnections?.();
        await Promise.race([
          new Promise((resolve) => srv.close(() => resolve())),
          new Promise((resolve) => { const t = setTimeout(resolve, 500); t.unref?.(); })
        ]);
      }
    },
    {
      name: 'clear-endpoint',
      run: () => clearEndpoint()
    }
  ]
});

app.whenReady().then(async () => {
  startup.mark('appReady');
  if (relaunchBrandedHost()) return;
  // 控制端口与主窗口创建/首屏加载并行，消除不必要的冷启动串行等待；预先吞掉孤立拒绝对话框，错误仍由后文 await 统一处理。
  controlReady = startControl();
  controlReady.catch(() => {});
  const icon = appIcon();
  const iconPath = appIconFile();
  // 先换 Dock 图标，再加载窗口；否则启动慢时会一直显示 Electron 默认图标。
  if (icon && process.platform === 'darwin' && app.dock) app.dock.setIcon(icon);
  const [savedBounds, savedThemeMode] = await Promise.all([savedBoundsPromise, savedThemePromise]);
  if (quitting || shutdownCoordinator.isStarted()) return;
  const displays = screen.getAllDisplays?.() || [];
  const primaryDisplay = screen.getPrimaryDisplay?.() || null;
  const initialBounds = smoke
    ? { width: 800, height: 600, maximized: false }
    : normalizeWindowBounds(savedBounds, displays, DEFAULT_WINDOW_BOUNDS, primaryDisplay);
  const { chrome } = themeController.apply(savedThemeMode);
  shell = new BrowserWindow({
    ...(Number.isFinite(initialBounds.x) && Number.isFinite(initialBounds.y) ? { x: initialBounds.x, y: initialBounds.y } : {}),
    width: initialBounds.width,
    height: initialBounds.height,
    minWidth: smoke ? 320 : MIN_WINDOW_WIDTH,
    minHeight: smoke ? 240 : MIN_WINDOW_HEIGHT,
    title: 'Pilot',
    backgroundColor: chrome.backgroundColor,
    ...(chrome.titleBarStyle ? { titleBarStyle: chrome.titleBarStyle } : {}),
    ...(chrome.trafficLightPosition ? { trafficLightPosition: chrome.trafficLightPosition } : {}),
    ...(chrome.titleBarOverlay ? { titleBarOverlay: chrome.titleBarOverlay } : {}),
    ...(icon ? { icon } : {}),
    webPreferences: {
      preload: join(here, 'preload.cjs'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
      additionalArguments: [
        `--pilot-workbench-origin=${origin}`,
        `--pilot-window-chrome=${chrome.chromePlatform}`
      ]
    }
  });
  startup.mark('windowCreated');
  // Windows 下 electron.exe 自带原子图标；创建后显式再设一次，标题栏和任务栏才会切成 Pilot。
  if (process.platform === 'win32' && icon) shell.setIcon(icon);
  // Windows 混合 DPI 副屏创建时可能按主屏缩放漂移，先校准目标屏坐标再决定是否最大化，避免最大化落错屏。
  if (!smoke && process.platform === 'win32'
    && Number.isFinite(initialBounds.x) && Number.isFinite(initialBounds.y)) {
    const targetDisp = screen.getDisplayMatching?.(initialBounds);
    if (targetDisp && primaryDisplay && targetDisp.scaleFactor !== primaryDisplay.scaleFactor) {
      shell.setBounds({
        x: initialBounds.x,
        y: initialBounds.y,
        width: initialBounds.width,
        height: initialBounds.height
      });
    }
  }
  if (initialBounds.maximized && !smoke) shell.maximize();

  offlineReconnector = createOfflineReconnector({
    healthUrl: `${origin}/api/health`,
    onReady: () => {
      startup.mark('backendReady');
      recordDiagnosticEvent('offline-reconnector-ready', origin);
      if (shell && !shell.isDestroyed() && !workbench.current()) {
        recoveryNonce = '';
        shell.loadURL(workbenchUrl).catch(() => {});
      }
    }
  });

  // Electron 25+ 点击链接时 will-frame-navigate 先于 will-navigate 触发；两处统一前置拦截恢复页一次性导出链接，且零 preload 授权。
  const handleRecoveryExportNavigation = (event, url) => {
    if (event.isMainFrame === false || !recoveryNonce || !shell || shell.isDestroyed()) return;
    if (!shell.webContents.getURL().startsWith('data:text/html')) return;
    const target = url || event.url;
    if (isValidRecoveryExportUrl(target, recoveryNonce)) {
      event.preventDefault();
      void runDiagnosticsExportFromShell();
    }
  };
  shell.webContents.on('will-frame-navigate', handleRecoveryExportNavigation);
  shell.webContents.on('will-navigate', handleRecoveryExportNavigation);
  installWorkbenchNavigation(shell.webContents, workbenchUrl, {
    // 等取消导航生效后再检查当前文档，避免将候选 URL 当成已提交页面。
    openPage: url => setImmediate(() => workbench.send('pilot-browser-open', url)),
    notify: message => setImmediate(() => workbench.send('pilot-navigation-notice', message))
  });
  installWorkbenchKeys(shell.webContents);
  shell.webContents.on('will-prevent-unload', (event) => {
    if (quitting) event.preventDefault();
  });
  shell.webContents.on('did-navigate', (_event, url) => {
    workbenchReady = false;
    if (url && !url.startsWith('data:')) recoveryNonce = '';
  });
  shell.webContents.on('did-finish-load', () => {
    if (workbench.current()) {
      recoveryNonce = '';
      offlineReconnector?.stop();
      crashPolicy.reset();
      startup.mark('backendReady');
      const hadDomReady = startup.snapshot().milestonesMs.domReady != null;
      if (hadDomReady) startup.markReload();
      else startup.mark('domReady');
    }
  });
  installMicrophonePermissions(shell.webContents, workbenchUrl, systemPreferences);
  shell.webContents.on('did-fail-load', (_event, code, desc, url, isMainFrame) => {
    if (!isMainFrame || code === -3 || smoke || url?.startsWith('data:')) return;
    startup.mark('backendOfflineAt');
    const summary = desc ? `${desc} (${code})` : `错误码 ${code}`;
    recordDiagnosticEvent('did-fail-load', summary);
    showRecoveryPage('offline', summary);
    offlineReconnector?.start();
  });
  shell.webContents.on('render-process-gone', (_event, details) => {
    if (smoke || !shell || shell.isDestroyed()) return;
    const reason = details?.reason || 'unknown';
    const exitCode = details?.exitCode ?? 'n/a';
    recordDiagnosticEvent('render-process-gone', `reason=${reason} exitCode=${exitCode}`);
    const decision = crashPolicy.onCrash({ reason, exitCode: details?.exitCode ?? 0, quitting });
    if (decision.action === 'ignore') return;
    if (decision.action === 'reload') {
      process.stderr.write(`主窗口渲染进程异常退出（${reason}，第 ${decision.attempt} 次自动恢复）。\n`);
      if (crashReloadTimer) clearTimeout(crashReloadTimer);
      crashReloadTimer = setTimeout(() => {
        crashReloadTimer = null;
        if (quitting || !shell || shell.isDestroyed()) return;
        shell.loadURL(workbenchUrl).catch(() => {
          // 若服务端已不可达并由 did-fail-load 切入离线恢复页，则不覆写离线文案。
          if (!quitting && !recoveryNonce && !workbench.current()) {
            showRecoveryPage('crashed', `渲染进程退出（${reason}，退出码 ${exitCode}）`);
          }
        });
      }, decision.delayMs);
      crashReloadTimer.unref?.();
      return;
    }
    process.stderr.write(`主窗口渲染进程短时间内多次异常退出（${reason}），已切换至安全恢复页。\n`);
    showRecoveryPage('crashed', `渲染进程多次异常退出（${reason}，退出码 ${exitCode}）`);
  });

  shell.on('unresponsive', () => {
    if (smoke || quitting || !shell || shell.isDestroyed()) return;
    recordDiagnosticEvent('window-unresponsive', 'renderer became unresponsive');
    if (unresponsiveTimer) clearTimeout(unresponsiveTimer);
    unresponsiveTimer = setTimeout(() => {
      unresponsiveTimer = null;
      if (quitting || !shell || shell.isDestroyed() || unresponsiveDialogOpen) return;
      const now = Date.now();
      if (now - lastUnresponsivePromptAt < 30_000) return;
      unresponsiveDialogOpen = true;
      lastUnresponsivePromptAt = now;
      void dialog.showMessageBox(shell, {
        type: 'warning',
        title: 'Pilot 工作台无响应',
        message: '工作台页面长时间未响应用户操作。',
        detail: '你可以继续等待恢复，或者立即重新加载工作台 / 导出脱敏诊断快照。',
        buttons: ['继续等待', '重新加载工作台', '导出诊断快照'],
        defaultId: 0,
        cancelId: 0
      }).then(({ response }) => {
        if (!shell || shell.isDestroyed()) return;
        if (response === 1) {
          if (workbench.current()) shell.webContents.reloadIgnoringCache();
          else reconnectWorkbench();
        } else if (response === 2) {
          void runDiagnosticsExportFromShell();
        }
      }).catch(() => {}).finally(() => {
        unresponsiveDialogOpen = false;
      });
    }, 5000);
    unresponsiveTimer.unref?.();
  });
  shell.on('responsive', () => {
    if (unresponsiveTimer) { clearTimeout(unresponsiveTimer); unresponsiveTimer = null; }
    recordDiagnosticEvent('window-responsive', 'renderer recovered');
  });

  startup.mark('loadStarted');
  if (!smoke) {
    try {
      await installLocalControlCookie(shell.webContents.session, origin, workbenchControlToken);
    } catch (error) {
      recordDiagnosticEvent('control-cookie-failed', error?.message || String(error));
    }
    shell.loadURL(workbenchUrl).catch(() => {});
  } else {
    shell.loadURL('about:blank');
  }

  // 非首屏外围能力放在 loadURL 之后初始化，与渲染进程并行。
  installMenu();
  app.setAboutPanelOptions({
    applicationName: 'Pilot',
    applicationVersion: app.getVersion(),
    ...(process.platform === 'darwin' && existsSync(iconPath) ? { iconPath } : {})
  });
  alerts = createDesktopAlertManager({
    BrowserWindow,
    Notification,
    screen,
    app,
    getShell: () => shell,
    onAction: (action) => workbench.send('pilot-alert-action', action),
    platform: process.platform,
    preloadPath: join(here, 'alert-preload.cjs'),
    icon,
    smoke
  });
  if (!smoke && icon && typeof Tray === 'function') {
    try {
      const trayIcon = process.platform === 'darwin'
        ? icon.resize({ width: 18, height: 18 })
        : process.platform === 'win32' ? icon.resize({ width: 32, height: 32 }) : icon;
      tray = new Tray(trayIcon);
      tray.on('click', () => {
        focusMainShell();
        refreshTrayMenu();
      });
      refreshTrayMenu();
    } catch {
      tray = null;
      if (runtimeStatus.minimizeToTray) runtimeStatus.minimizeToTray = false;
    }
  }
  const handleShellViewportChange = () => {
    scheduleSaveBounds();
    place(activeTab());
  };
  shell.on('resize', handleShellViewportChange);
  shell.on('move', scheduleSaveBounds);
  shell.on('maximize', handleShellViewportChange);
  shell.on('unmaximize', handleShellViewportChange);
  shell.on('enter-full-screen', () => place(activeTab()));
  shell.on('leave-full-screen', () => place(activeTab()));
  shell.on('minimize', () => {
    const current = activeTab();
    if (current) detachView(current, { captureCover: true });
  });
  shell.on('restore', () => place(activeTab()));
  shell.on('show', () => {
    refreshTrayMenu();
    place(activeTab());
  });
  shell.on('hide', () => {
    refreshTrayMenu();
    const current = activeTab();
    if (current) detachView(current, { captureCover: true });
  });
  screen.on?.('display-removed', ensureWindowOnScreen);
  screen.on?.('display-metrics-changed', ensureWindowOnScreen);
  shell.on('close', (event) => {
    windowStateStore?.capture(shell);
    if (quitting || smoke) return;
    if (shouldHideOnClose({ minimizeToTray: runtimeStatus.minimizeToTray, trayAvailable: Boolean(tray) })) {
      event.preventDefault();
      shell.hide();
      refreshTrayMenu();
      return;
    }
    if (runtimeStatus.runningCount > 0 || runtimeStatus.pendingCount > 0) {
      event.preventDefault();
      const total = runtimeStatus.runningCount + runtimeStatus.pendingCount;
      void dialog.showMessageBox(shell, {
        type: 'question',
        title: '关闭 Pilot 主窗口',
        message: `当前仍有 ${total} 项运行中或待处理的任务。`,
        detail: tray
          ? '隐藏到后台会继续执行并在完成或需要批准时提醒你；直接退出将中断本地桌面会话视图。'
          : '直接退出将中断本地桌面会话视图。当前系统没有可用托盘，无法隐藏到后台。',
        buttons: tray ? ['隐藏到后台继续', '仍要退出', '取消'] : ['仍要退出', '取消'],
        defaultId: 0,
        cancelId: tray ? 2 : 1
      }).then(({ response }) => {
        if (!shell || shell.isDestroyed()) return;
        if (response === 0 && tray) {
          shell.hide();
          refreshTrayMenu();
        } else if ((tray && response === 1) || (!tray && response === 0)) {
          quitting = true;
          shell.close();
        }
      }).catch(() => {});
    }
  });
  shell.on('focus', () => {
    try { shell.flashFrame(false); } catch { /* 平台不支持任务栏闪烁时忽略 */ }
    workbench.send('pilot-window-focus', { focused: true });
  });
  shell.on('blur', () => {
    workbench.send('pilot-window-focus', { focused: false });
  });
  shell.on('closed', () => {
    screen.removeListener?.('display-removed', ensureWindowOnScreen);
    screen.removeListener?.('display-metrics-changed', ensureWindowOnScreen);
    if (unresponsiveTimer) { clearTimeout(unresponsiveTimer); unresponsiveTimer = null; }
    if (crashReloadTimer) { clearTimeout(crashReloadTimer); crashReloadTimer = null; }
    for (const tab of tabs.values()) {
      if (tab.detached && tab.window && !tab.window.isDestroyed()) tab.window.close();
    }
    elementPicker.cancelAll();
    offlineReconnector?.stop();
    alerts?.destroy();
    alerts = null;
    shell = null;
  });

  if (pendingFocusOnReady) {
    pendingFocusOnReady = false;
    focusMainShell();
  }
  await Promise.all([controlReady, recentsPromise]);
  if (quitting || shutdownCoordinator.isStarted()) {
    if (controlServer) {
      controlServer.closeAllConnections?.();
      controlServer.close();
      controlServer = null;
    }
    return;
  }
  await writeEndpoint();
}).catch((error) => {
  process.stderr.write(String(error && error.stack || error) + '\n');
  quitting = true;
  void shutdownCoordinator.run('startup-error').finally(() => app.exit(1));
});

app.on('activate', () => {
  focusMainShell();
});

app.on('before-quit', () => {
  quitting = true;
});

app.on('will-quit', (event) => {
  if (shutdownCoordinator.isCompleted()) return;
  event.preventDefault();
  quitting = true;
  void shutdownCoordinator.run('will-quit').finally(() => app.exit(0));
});

app.on('window-all-closed', () => {
  quitting = true;
  app.quit();
});

const exitSignals = process.platform === 'win32' ? ['SIGINT', 'SIGTERM', 'SIGBREAK'] : ['SIGINT', 'SIGTERM'];
for (const signal of exitSignals) {
  process.on(signal, () => {
    quitting = true;
    void shutdownCoordinator.run(signal).finally(() => app.exit(0));
  });
}
