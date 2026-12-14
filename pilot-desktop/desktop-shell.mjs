/**
 * 桌面壳纯逻辑助手：窗口位置持久化与多屏恢复、原子落盘、进程树退出、
 * 崩溃限频自愈、冷启动耗时打点、脱敏诊断快照、托盘与防休眠控制。
 * 严禁导入 electron，确保 Windows / macOS / Linux 下都可离线单测且供 start.mjs / prepare-runtime.mjs 复用。
 */

import { execFile } from 'node:child_process';
import { mkdir, open, readFile, rename, rm, stat, writeFile } from 'node:fs/promises';
import { basename, dirname, join } from 'node:path';
import { performance } from 'node:perf_hooks';

export const DEFAULT_WINDOW_BOUNDS = { width: 1280, height: 840, maximized: false };
export const MIN_WINDOW_WIDTH = 720;
export const MIN_WINDOW_HEIGHT = 520;
export const THEME_BACKGROUNDS = { dark: '#0e0e10', light: '#f6f6f8' };

const WIN_RETRYABLE_RENAME_CODES = new Set(['EPERM', 'EACCES', 'EBUSY']);
const RENAME_RETRY_DELAYS_MS = [25, 60, 120];
let atomicTmpSeq = 0;

function sleep(ms) {
  return new Promise((resolve) => {
    const timer = setTimeout(resolve, ms);
    timer.unref?.();
  });
}

/** 按用户主题偏好与系统深浅色解析首屏窗口底色，消除深浅主题切换时的启动闪屏。 */
export function resolveThemeMode(themeMode, shouldUseDarkColors = false) {
  const normalized = String(themeMode || '').trim().toLowerCase();
  if (normalized === 'dark') return 'dark';
  if (normalized === 'light') return 'light';
  return shouldUseDarkColors ? 'dark' : 'light';
}

export function resolveThemeBackground(themeMode, shouldUseDarkColors = false) {
  return THEME_BACKGROUNDS[resolveThemeMode(themeMode, shouldUseDarkColors)];
}

/**
 * 跨平台主窗口标题栏配置：
 * - macOS：hiddenInset 保留红黄绿交通灯，位置对齐前端独立的窗口标题带（--window-chrome-h: 36px）；
 * - Windows：hidden + titleBarOverlay 保留原生最小化/最大化/关闭控件，高度与同一条窗口标题带一致；
 * - Linux 与 smoke 模式：保留标准系统标题栏，尊重桌面环境与自动化测试几何约定。
 */
export function windowChromeOptions({ platform = process.platform, dark = false, smoke = false } = {}) {
  const backgroundColor = dark ? THEME_BACKGROUNDS.dark : THEME_BACKGROUNDS.light;
  if (smoke) return { backgroundColor, integratedTitleBar: false, chromePlatform: 'standard' };
  if (platform === 'darwin') {
    return {
      backgroundColor,
      titleBarStyle: 'hiddenInset',
      trafficLightPosition: { x: 14, y: 12 },
      integratedTitleBar: true,
      chromePlatform: 'darwin'
    };
  }
  if (platform === 'win32') {
    return {
      backgroundColor,
      titleBarStyle: 'hidden',
      titleBarOverlay: {
        color: backgroundColor,
        symbolColor: dark ? '#e4e4e7' : '#18181b',
        height: 36
      },
      integratedTitleBar: true,
      chromePlatform: 'win32'
    };
  }
  return { backgroundColor, integratedTitleBar: false, chromePlatform: 'standard' };
}

/**
 * 桌面主题实时同步控制器：
 * 追踪当前 themeMode（system/dark/light），在 system 模式下监听 nativeTheme 的 updated 事件，
 * 并在退出阶段注销监听，避免主窗口、Windows titleBarOverlay 及浏览器视图滞留旧底色。
 */
export function createThemeSyncController({
  nativeTheme,
  platform = process.platform,
  smoke = false,
  onApply
} = {}) {
  let themeMode = 'light';
  let applying = false;
  let disposed = false;

  function normalize(mode) {
    const value = String(mode || '').trim().toLowerCase();
    return ['light', 'dark', 'system'].includes(value) ? value : 'light';
  }

  function current() {
    const dark = resolveThemeMode(themeMode, Boolean(nativeTheme?.shouldUseDarkColors)) === 'dark';
    const chrome = windowChromeOptions({ platform, dark, smoke });
    return { themeMode, dark, theme: dark ? 'dark' : 'light', chrome };
  }

  function apply(mode = themeMode) {
    themeMode = normalize(mode);
    applying = true;
    try {
      if (nativeTheme) {
        try { nativeTheme.themeSource = themeMode; } catch { /* 无头环境可能不支持 themeSource */ }
      }
    } finally {
      applying = false;
    }
    const state = current();
    onApply?.(state);
    return state;
  }

  const onNativeUpdated = () => {
    if (disposed || applying || themeMode !== 'system') return;
    onApply?.(current());
  };

  nativeTheme?.on?.('updated', onNativeUpdated);

  function destroy() {
    if (disposed) return;
    disposed = true;
    if (typeof nativeTheme?.removeListener === 'function') {
      nativeTheme.removeListener('updated', onNativeUpdated);
    } else if (typeof nativeTheme?.off === 'function') {
      nativeTheme.off('updated', onNativeUpdated);
    }
  }

  return {
    apply,
    current,
    getThemeMode: () => themeMode,
    destroy
  };
}

export function shouldHideOnClose({ minimizeToTray, trayAvailable }) {
  return Boolean(minimizeToTray && trayAvailable);
}

function validWorkArea(display) {
  const a = display?.workArea;
  return Boolean(a && Number.isFinite(a.x) && Number.isFinite(a.y) && a.width > 0 && a.height > 0);
}

function resolvePrimaryDisplay(list, primaryDisplay) {
  if (validWorkArea(primaryDisplay)) {
    if (primaryDisplay.id != null) {
      const byId = list.find((d) => d.id === primaryDisplay.id);
      if (byId) return byId;
    }
    return primaryDisplay;
  }
  return list.find((d) => d.bounds?.x === 0 && d.bounds?.y === 0)
    || list.find((d) => d.workArea.x === 0 && d.workArea.y === 0)
    || list[0]
    || null;
}

/**
 * 归一化并校验窗口恢复矩形：
 * - 与某块可用显示器 workArea 交集达到最小可见阈值时，保留在该显示器内并夹紧边界；
 * - 外接屏断开或坐标越界（含 Windows 最小化 -32000 异常值与极窄擦边）时，自动居中回落到主屏安全区域。
 */
export function normalizeWindowBounds(saved, displays, fallback = DEFAULT_WINDOW_BOUNDS, primaryDisplay = null) {
  const baseWidth = Math.max(MIN_WINDOW_WIDTH, Math.round(Number(fallback?.width) || DEFAULT_WINDOW_BOUNDS.width));
  const baseHeight = Math.max(MIN_WINDOW_HEIGHT, Math.round(Number(fallback?.height) || DEFAULT_WINDOW_BOUNDS.height));
  const list = Array.isArray(displays) ? displays.filter(validWorkArea) : [];
  const primary = resolvePrimaryDisplay(list, primaryDisplay);

  if (!saved || typeof saved !== 'object') {
    const firstArea = primary?.workArea;
    if (!firstArea) return { width: baseWidth, height: baseHeight, maximized: false };
    return {
      width: Math.min(baseWidth, firstArea.width),
      height: Math.min(baseHeight, firstArea.height),
      maximized: false
    };
  }

  const rawWidthNum = Number(saved.width);
  const rawHeightNum = Number(saved.height);
  const rawWidth = Number.isFinite(rawWidthNum) && rawWidthNum > 0 ? Math.round(rawWidthNum) : baseWidth;
  const rawHeight = Number.isFinite(rawHeightNum) && rawHeightNum > 0 ? Math.round(rawHeightNum) : baseHeight;
  const probeWidth = Math.max(MIN_WINDOW_WIDTH, rawWidth);
  const probeHeight = Math.max(MIN_WINDOW_HEIGHT, rawHeight);
  const hasPos = Number.isFinite(saved.x) && Number.isFinite(saved.y);
  const maximized = Boolean(saved.isMaximized ?? saved.maximized);

  if (!list.length) {
    return {
      ...(hasPos ? { x: Math.round(saved.x), y: Math.round(saved.y) } : {}),
      width: probeWidth,
      height: probeHeight,
      maximized
    };
  }

  if (!hasPos) {
    const area = primary.workArea;
    const width = Math.min(Math.max(Math.min(MIN_WINDOW_WIDTH, area.width), rawWidth), area.width);
    const height = Math.min(Math.max(Math.min(MIN_WINDOW_HEIGHT, area.height), rawHeight), area.height);
    return { width, height, maximized };
  }

  const minVisibleW = Math.min(120, Math.max(40, Math.round(probeWidth * 0.2)));
  const minVisibleH = Math.min(80, Math.max(40, Math.round(probeHeight * 0.2)));
  const rx1 = Math.round(saved.x);
  const ry1 = Math.round(saved.y);
  const rx2 = rx1 + probeWidth;
  const ry2 = ry1 + probeHeight;

  let matched = null;
  let bestOverlap = 0;
  for (const disp of list) {
    const a = disp.workArea;
    const ox = Math.max(0, Math.min(rx2, a.x + a.width) - Math.max(rx1, a.x));
    const oy = Math.max(0, Math.min(ry2, a.y + a.height) - Math.max(ry1, a.y));
    if (ox < minVisibleW || oy < minVisibleH) continue;
    const area = ox * oy;
    if (area > bestOverlap) {
      bestOverlap = area;
      matched = disp;
    }
  }

  if (matched) {
    const area = matched.workArea;
    const width = Math.min(Math.max(Math.min(MIN_WINDOW_WIDTH, area.width), rawWidth), area.width);
    const height = Math.min(Math.max(Math.min(MIN_WINDOW_HEIGHT, area.height), rawHeight), area.height);
    const x = Math.max(area.x, Math.min(rx1, area.x + area.width - width));
    const y = Math.max(area.y, Math.min(ry1, area.y + area.height - height));
    return { x, y, width, height, maximized };
  }

  const area = primary.workArea;
  const width = Math.min(Math.max(Math.min(MIN_WINDOW_WIDTH, area.width), rawWidth), area.width);
  const height = Math.min(Math.max(Math.min(MIN_WINDOW_HEIGHT, area.height), rawHeight), area.height);
  const x = area.x + Math.floor((area.width - width) / 2);
  const y = area.y + Math.floor((area.height - height) / 2);
  return { x, y, width, height, maximized };
}

/**
 * 跨平台同目录原子写文件：
 * 写临时文件后再 rename 替换，避免崩溃截断；Windows 下对杀毒/索引瞬时占锁（EPERM/EACCES/EBUSY）做短退避重试。
 */
export async function writeFileAtomic(filePath, content, options = {}) {
  const {
    mode = 0o600,
    dirMode,
    createDir = true,
    platform = process.platform,
    retryDelaysMs = RENAME_RETRY_DELAYS_MS,
    delayFn = sleep,
    fsOps = { mkdir, writeFile, rename, rm }
  } = options;
  const dir = dirname(filePath);
  const tmpPath = join(dir, `.${basename(filePath)}.${process.pid}.${++atomicTmpSeq}.tmp`);
  if (createDir) {
    await fsOps.mkdir(dir, dirMode !== undefined ? { recursive: true, mode: dirMode } : { recursive: true });
  }
  try {
    await fsOps.writeFile(tmpPath, content, { encoding: 'utf8', mode });
    let attempt = 0;
    for (;;) {
      try {
        await fsOps.rename(tmpPath, filePath);
        return;
      } catch (error) {
        const retryable = platform === 'win32' && WIN_RETRYABLE_RENAME_CODES.has(error?.code);
        if (!retryable || attempt >= retryDelaysMs.length) throw error;
        await delayFn(retryDelaysMs[attempt++]);
      }
    }
  } catch (error) {
    await fsOps.rm(tmpPath, { force: true }).catch(() => {});
    throw error;
  }
}

const jsonWriteQueues = new Map();

/**
 * 同路径串行合并的异步原子 JSON 写入器：绝不阻塞主线程，高并发写同一文件时仅落盘最新快照。
 */
export function writeJsonAtomic(filePath, value, options = {}) {
  const payload = JSON.stringify(value);
  let state = jsonWriteQueues.get(filePath);
  if (!state) {
    state = { running: false, hasNext: false, nextPayload: '', nextOptions: options, waiters: [] };
    jsonWriteQueues.set(filePath, state);
  }
  state.hasNext = true;
  state.nextPayload = payload;
  state.nextOptions = options;
  return new Promise((resolve, reject) => {
    state.waiters.push({ resolve, reject });
    if (state.running) return;
    state.running = true;
    void (async () => {
      try {
        while (state.hasNext) {
          const currentPayload = state.nextPayload;
          const currentOptions = state.nextOptions;
          const batchWaiters = state.waiters.splice(0, state.waiters.length);
          state.hasNext = false;
          try {
            await writeFileAtomic(filePath, currentPayload, currentOptions);
            for (const w of batchWaiters) w.resolve();
          } catch (error) {
            for (const w of batchWaiters) w.reject(error);
          }
        }
      } finally {
        state.running = false;
        if (!state.hasNext && state.waiters.length === 0) jsonWriteQueues.delete(filePath);
      }
    })();
  });
}

/**
 * 窗口状态读写管理器：防抖保存 x/y/width/height/isMaximized，忽略最小化与全屏几何污染，退出前可同步 flush。
 */
export function createWindowStateStore({
  filePath,
  legacyFilePath = '',
  debounceMs = 400,
  readFileFn = readFile,
  writeJsonFn = writeJsonAtomic,
  onError
} = {}) {
  let timer = null;
  let lastNormalBounds = null;
  let lastSnapshot = null;

  function isValidRect(rect) {
    return Boolean(rect && Number.isFinite(rect.x) && Number.isFinite(rect.y)
      && Number.isFinite(rect.width) && Number.isFinite(rect.height)
      && rect.width >= 200 && rect.height >= 150);
  }

  async function readFrom(path) {
    if (!path) return null;
    try {
      const parsed = JSON.parse(await readFileFn(path, 'utf8'));
      if (!parsed || typeof parsed !== 'object') return null;
      return parsed;
    } catch {
      return null;
    }
  }

  async function load() {
    const saved = (await readFrom(filePath)) || (legacyFilePath && legacyFilePath !== filePath ? await readFrom(legacyFilePath) : null);
    if (saved && isValidRect(saved)) {
      lastNormalBounds = {
        x: Math.round(saved.x),
        y: Math.round(saved.y),
        width: Math.round(saved.width),
        height: Math.round(saved.height)
      };
    }
    return saved;
  }

  function capture(win) {
    if (!win || win.isDestroyed?.()) return lastSnapshot;
    if (win.isMinimized?.()) return lastSnapshot;
    const isMaximized = Boolean(win.isMaximized?.());
    const isFullScreen = Boolean(win.isFullScreen?.());
    const raw = (isMaximized || isFullScreen) && typeof win.getNormalBounds === 'function'
      ? win.getNormalBounds()
      : win.getBounds?.();
    if (!isMaximized && !isFullScreen && isValidRect(raw)) {
      lastNormalBounds = {
        x: Math.round(raw.x),
        y: Math.round(raw.y),
        width: Math.round(raw.width),
        height: Math.round(raw.height)
      };
    } else if (!lastNormalBounds && isValidRect(raw)) {
      lastNormalBounds = {
        x: Math.round(raw.x),
        y: Math.round(raw.y),
        width: Math.round(raw.width),
        height: Math.round(raw.height)
      };
    }
    const base = lastNormalBounds || (isValidRect(raw) ? {
      x: Math.round(raw.x),
      y: Math.round(raw.y),
      width: Math.round(raw.width),
      height: Math.round(raw.height)
    } : null);
    if (!base) return lastSnapshot;
    lastSnapshot = { ...base, isMaximized };
    return lastSnapshot;
  }

  async function persist(snapshot) {
    if (!snapshot || !filePath) return false;
    try {
      await writeJsonFn(filePath, snapshot);
      return true;
    } catch (error) {
      onError?.(error);
      return false;
    }
  }

  function scheduleSave(win) {
    const snapshot = capture(win);
    if (!snapshot) return;
    if (timer) clearTimeout(timer);
    timer = setTimeout(() => {
      timer = null;
      void persist(lastSnapshot);
    }, debounceMs);
    timer.unref?.();
  }

  async function flush(win) {
    if (timer) {
      clearTimeout(timer);
      timer = null;
    }
    const snapshot = win ? capture(win) : lastSnapshot;
    return persist(snapshot);
  }

  function cancel() {
    if (timer) {
      clearTimeout(timer);
      timer = null;
    }
  }

  return {
    load,
    capture,
    scheduleSave,
    flush,
    cancel,
    getLastSnapshot: () => lastSnapshot
  };
}

export function formatTrayStatus(
  { runningCount = 0, pendingCount = 0 } = {},
  { separator = ' · ', prefix = '状态：', idle = '状态：空闲就绪' } = {}
) {
  const parts = [];
  if (pendingCount > 0) parts.push(`${pendingCount} 项待处理`);
  if (runningCount > 0) parts.push(`${runningCount} 项执行中`);
  return parts.length ? `${prefix}${parts.join(separator)}` : idle;
}

export function buildTrayMenuTemplate({
  runningCount = 0,
  pendingCount = 0,
  dndActive = false,
  keepAwake = false,
  windowVisible = true,
  handlers = {}
} = {}) {
  const statusLabel = formatTrayStatus({ runningCount, pendingCount });
  return [
    { label: statusLabel, enabled: false },
    { type: 'separator' },
    {
      label: windowVisible ? '隐藏主窗口' : '显示主窗口',
      click: () => handlers.toggleWindow?.()
    },
    ...(pendingCount > 0
      ? [{ label: `处理待确认事项 (${pendingCount})`, click: () => handlers.focusPending?.() }]
      : []),
    { label: '新建任务', click: () => handlers.newTask?.() },
    { type: 'separator' },
    {
      label: '勿扰模式（暂停声音与浮窗）',
      type: 'checkbox',
      checked: Boolean(dndActive),
      click: () => handlers.toggleDnd?.()
    },
    {
      label: '任务执行时防系统休眠',
      type: 'checkbox',
      checked: Boolean(keepAwake),
      click: () => handlers.toggleKeepAwake?.()
    },
    { type: 'separator' },
    { label: '导出脱敏诊断快照…', click: () => handlers.exportDiagnostics?.() },
    { label: '退出 Pilot', click: () => handlers.quit?.() }
  ];
}

export function createPowerAwakeController({ powerSaveBlocker } = {}) {
  let blockerId = null;

  function release() {
    if (blockerId == null) return false;
    try {
      if (powerSaveBlocker?.isStarted?.(blockerId) !== false) powerSaveBlocker?.stop?.(blockerId);
    } catch {
      // 平台接口受限时忽略停止错误
    }
    blockerId = null;
    return true;
  }

  function update({ keepAwake = false, runningCount = 0 } = {}) {
    if (!keepAwake || !(runningCount > 0)) {
      release();
      return false;
    }
    if (blockerId != null && powerSaveBlocker?.isStarted?.(blockerId) !== false) return true;
    if (typeof powerSaveBlocker?.start !== 'function') return false;
    try {
      blockerId = powerSaveBlocker.start('prevent-app-suspension');
      return blockerId != null;
    } catch {
      blockerId = null;
      return false;
    }
  }

  return {
    update,
    release,
    destroy: release,
    isActive: () => blockerId != null
  };
}

export function createOfflineReconnector({
  healthUrl,
  intervalMs = 2500,
  initialDelaysMs = [500, 1000],
  timeoutMs = 1500,
  fetchImpl = globalThis.fetch,
  onReady
} = {}) {
  let timer = null;
  let active = false;
  let checking = false;
  let step = 0;

  function nextDelay() {
    if (Array.isArray(initialDelaysMs) && step < initialDelaysMs.length) {
      return Math.max(50, Number(initialDelaysMs[step++]) || intervalMs);
    }
    return intervalMs;
  }

  function scheduleNext() {
    if (!active || timer) return;
    timer = setTimeout(async () => {
      timer = null;
      await probe();
      if (active) scheduleNext();
    }, nextDelay());
    timer.unref?.();
  }

  async function probe() {
    if (!active || checking || typeof fetchImpl !== 'function' || !healthUrl) return false;
    checking = true;
    const controller = typeof AbortController === 'function' ? new AbortController() : null;
    const abortTimer = controller ? setTimeout(() => controller.abort(), timeoutMs) : null;
    try {
      const response = await fetchImpl(healthUrl, {
        cache: 'no-store',
        ...(controller ? { signal: controller.signal } : {})
      });
      if (active && response?.ok) {
        stop();
        onReady?.();
        return true;
      }
    } catch {
      // 服务尚未恢复，继续下轮探测
    } finally {
      clearTimeout(abortTimer);
      checking = false;
    }
    return false;
  }

  function start() {
    if (active || !healthUrl) return;
    active = true;
    step = 0;
    scheduleNext();
  }

  function stop() {
    active = false;
    step = 0;
    if (timer) {
      clearTimeout(timer);
      timer = null;
    }
  }

  return {
    start,
    stop,
    probe,
    isActive: () => active
  };
}

function defaultExecFile(cmd, args, options) {
  return new Promise((resolve, reject) => {
    execFile(cmd, args, options, (error, stdout, stderr) => {
      if (error) {
        error.stdout = stdout;
        error.stderr = stderr;
        reject(error);
        return;
      }
      resolve({ stdout, stderr });
    });
  });
}

function defaultIsAlive(pid, killFn) {
  try {
    killFn(pid, 0);
    return true;
  } catch (error) {
    return error?.code === 'EPERM';
  }
}

function signalPosixTree(pid, signal, killFn) {
  try {
    killFn(-pid, signal);
    return 'group';
  } catch (error) {
    if (error?.code !== 'ESRCH') throw error;
  }
  try {
    killFn(pid, signal);
    return 'direct';
  } catch (error) {
    if (error?.code === 'ESRCH') return 'exited';
    throw error;
  }
}

/**
 * 跨平台进程树安全终止，消灭僵尸子进程：
 * - Windows：先 `taskkill /pid <pid> /T` 温和关闭，超时或强制时升级 `/T /F`（退出码 128 视为已退出）；
 * - macOS / Linux：先向进程组 `-pid` 发 SIGTERM（ESRCH 回退直接 pid），超时升级 SIGKILL。
 */
export async function terminateProcessTree(pid, options = {}) {
  if (!Number.isInteger(pid) || pid <= 0) return { ok: true, alreadyExited: true, forced: false };
  const {
    platform = process.platform,
    graceMs = 3000,
    pollMs = 100,
    force = false,
    killFn = (target, sig) => process.kill(target, sig),
    execFileFn = defaultExecFile,
    delayFn = sleep,
    nowFn = () => performance.now()
  } = options;

  const isAlive = () => defaultIsAlive(pid, killFn);

  if (platform === 'win32') {
    const runTaskkill = async (extraArgs, { allowFailure = false } = {}) => {
      try {
        await execFileFn('taskkill', ['/pid', String(pid), '/T', ...extraArgs], {
          windowsHide: true,
          timeout: Math.max(2000, graceMs)
        });
        return 'ok';
      } catch (error) {
        if (error?.code === 128 || error?.status === 128) return 'exited';
        if (allowFailure) return 'needs-force';
        throw error;
      }
    };
    if (!force) {
      // 无 GUI 窗口的子进程（Renderer/GPU/Crashpad）在无 /F 时会使 taskkill 返回退出码 1；
      // 不能直接抛错中断，而是继续观察主进程是否在宽限期内响应 WM_CLOSE 退出，未退出再升级 /T /F。
      const soft = await runTaskkill([], { allowFailure: true });
      if (soft === 'exited') return { ok: true, alreadyExited: true, forced: false };
      const deadline = nowFn() + Math.max(0, graceMs);
      while (isAlive() && nowFn() < deadline) await delayFn(pollMs);
      if (!isAlive()) return { ok: true, alreadyExited: false, forced: false };
    }
    const hard = await runTaskkill(['/F']);
    return { ok: true, alreadyExited: hard === 'exited', forced: true };
  }

  if (!force) {
    const soft = signalPosixTree(pid, 'SIGTERM', killFn);
    if (soft === 'exited') return { ok: true, alreadyExited: true, forced: false };
    const deadline = nowFn() + Math.max(0, graceMs);
    while (isAlive() && nowFn() < deadline) await delayFn(pollMs);
    if (!isAlive()) return { ok: true, alreadyExited: false, forced: false };
  }
  const hard = signalPosixTree(pid, 'SIGKILL', killFn);
  return { ok: true, alreadyExited: hard === 'exited', forced: true };
}

/**
 * 优雅退出协调器：并发防重入、单步异常隔离、超时看门狗兜底强退。
 */
export function createShutdownCoordinator({ steps = [], timeoutMs = 3000, onForceExit, onError } = {}) {
  let inflight = null;
  let completed = false;

  function run(reason = 'quit') {
    if (inflight) return inflight;
    inflight = (async () => {
      let forced = false;
      const watchdog = timeoutMs > 0 ? setTimeout(() => {
        if (completed) return;
        forced = true;
        try { onForceExit?.(reason); } catch { /* 忽略兜底异常 */ }
      }, timeoutMs) : null;
      watchdog?.unref?.();
      try {
        for (const step of steps) {
          if (!step) continue;
          const fn = typeof step === 'function' ? step : step.run;
          const name = typeof step === 'function' ? '' : (step.name || '');
          try {
            await fn(reason);
          } catch (error) {
            onError?.(name, error);
          }
        }
        completed = true;
        return { ok: true, forced };
      } finally {
        if (watchdog) clearTimeout(watchdog);
      }
    })();
    return inflight;
  }

  return {
    run,
    isStarted: () => Boolean(inflight),
    isCompleted: () => completed
  };
}

/**
 * 渲染进程崩溃自愈限频策略：滑动窗口内有限退避自动重载，超限切入带诊断入口的降级页，防止死循环。
 */
export function createCrashRecoveryPolicy({
  windowMs = 60_000,
  maxAutoReloads = 2,
  backoffMs = [300, 1200],
  nowFn = () => performance.now()
} = {}) {
  const recent = [];

  function onCrash({ reason = 'crashed', exitCode = 0, quitting = false } = {}) {
    if (quitting || reason === 'clean-exit') return { action: 'ignore', delayMs: 0, attempt: 0, reason, exitCode };
    const now = nowFn();
    while (recent.length && now - recent[0] > windowMs) recent.shift();
    if (recent.length < maxAutoReloads) {
      const attempt = recent.length + 1;
      recent.push(now);
      const delayMs = backoffMs[Math.min(attempt - 1, backoffMs.length - 1)] ?? 500;
      return { action: 'reload', delayMs, attempt, reason, exitCode };
    }
    return { action: 'fallback', delayMs: 0, attempt: recent.length + 1, reason, exitCode };
  }

  function reset() {
    recent.length = 0;
  }

  return { onCrash, reset };
}

/**
 * 轻量冷启动单调时钟打点（基于 performance.now()）：
 * 首次里程碑幂等写入，后续页面刷新不覆盖冷启动记录。
 */
export function createStartupTracker({ nowFn = () => performance.now(), startedAt = new Date().toISOString() } = {}) {
  const milestones = { processStart: 0 };
  let reloadCount = 0;

  function roundMs(value) {
    return Math.round(value * 100) / 100;
  }

  function mark(name, explicitMs) {
    if (!name || Object.prototype.hasOwnProperty.call(milestones, name)) return milestones[name] ?? null;
    const value = explicitMs === null ? null : roundMs(explicitMs ?? nowFn());
    milestones[name] = value;
    return value;
  }

  function markReload() {
    reloadCount += 1;
    return reloadCount;
  }

  function diff(fromKey, toKey) {
    const a = milestones[fromKey];
    const b = milestones[toKey];
    if (typeof a !== 'number' || typeof b !== 'number') return null;
    return roundMs(Math.max(0, b - a));
  }

  function snapshot() {
    return {
      startedAt,
      clock: 'monotonic-performance-now',
      milestonesMs: { ...milestones },
      durationsMs: {
        bootToMainMs: diff('processStart', 'mainEvaluated'),
        cdpProbeMs: diff('mainEvaluated', 'cdpPortReady'),
        mainToAppReadyMs: diff('mainEvaluated', 'appReady'),
        appReadyToWindowMs: diff('appReady', 'windowCreated'),
        windowToLoadStartMs: diff('windowCreated', 'loadStarted'),
        controlServerInitMs: diff('appReady', 'controlServerReady'),
        loadStartToBackendReadyMs: diff('loadStarted', 'backendReady'),
        loadStartToDomReadyMs: diff('loadStarted', 'domReady'),
        loadStartToFirstScreenMs: diff('loadStarted', 'firstScreenReady'),
        totalToWindowMs: diff('processStart', 'windowCreated'),
        totalToDomReadyMs: diff('processStart', 'domReady'),
        totalToFirstScreenMs: diff('processStart', 'firstScreenReady')
      },
      reloadCount
    };
  }

  return { mark, markReload, snapshot };
}

const REDACTED = '[已遮挡]';
const SENSITIVE_OBJECT_KEY = /^(?:api[_-]?key|apikey|x-api-key|x_api_key|x-pilot-token|x-pilot-control-token|access[_-]?token|refresh[_-]?token|id[_-]?token|client[_-]?secret|private[_-]?key|password|passwd|authorization|cookie|set-cookie|secret|token|controltoken|aws_secret_access_key|aws_session_token)$/i;
const INLINE_URL_CRED = /\b((?:https?|wss?|socks5?|s?ftp|ssh|postgres(?:ql)?|mysql|mongodb(?:\+srv)?|rediss?|amqps?):\/\/)(?!\[已遮挡\]@)([^:/@\s"'<>\\]+(?::[^/@\s"'<>\\]*)?)@/gi;
// 严格线性 O(N) 分支：跳过成对 \\ 而不吃掉转义引号 \" 或换行 \n，杜绝 ReDoS 与 JSON 语法破坏。
const AUTH_HEADER = /(\bauthorization[\t ]*:[\t ]*)(?!(?:(?:bearer|basic|token|apikey|digest|aws4-hmac-sha256)[\t ]+)?\[已遮挡\])((?:(?:bearer|basic|token|apikey|digest|aws4-hmac-sha256)[\t ]+)?)(?:[^\s"',}|\\]+|\\\\)+(?:[ \t]+(?:[^\s"',}|\\]+|\\\\)+)*/gi;
const COOKIE_HEADER = /(^|[\r\n\t "'])((?:set-)?cookie[\t ]*:[\t ]*)(?!\[已遮挡\])(?:[^\s"|\\]+|\\\\)+(?:[ \t]+(?:[^\s"|\\]+|\\\\)+)*/gi;
const JSON_SECRET_FIELD = /("(?:api[_-]?key|apikey|x-api-key|x_api_key|x-pilot-token|x-pilot-control-token|access[_-]?token|refresh[_-]?token|id[_-]?token|secret|client[_-]?secret|private[_-]?key|password|passwd|authorization|cookie|set-cookie|token|controltoken|aws_secret_access_key|aws_session_token)"\s*:\s*")((?:\\.|[^"\\]){2,})(")/gi;
const ESCAPED_JSON_SECRET_FIELD = /(\\"(?:api[_-]?key|apikey|x-api-key|x-pilot-token|x-pilot-control-token|access[_-]?token|refresh[_-]?token|secret|client[_-]?secret|private[_-]?key|password|passwd|authorization|cookie|set-cookie|token|controltoken)\\"\s*:\s*\\")((?:(?!\\").){2,})(\\")/gi;
const ESCAPED_QUOTED_SECRET_KV = /(\b(?:api[_-]?key|apikey|x-api-key|x-pilot-token|x-pilot-control-token|access[_-]?token|refresh[_-]?token|client[_-]?secret|private[_-]?key|password|passwd|authorization|cookie|set-cookie|secret|token|controltoken)\s*[=:]\s*)(\\")((?!\[已遮挡\]\\")(?:(?!\\")[^\r\n]){2,})(\\")/gi;
const QUOTED_SECRET_KV = /(\b(?:api[_-]?key|apikey|x-api-key|x-pilot-token|x-pilot-control-token|access[_-]?token|refresh[_-]?token|client[_-]?secret|private[_-]?key|password|passwd|authorization|cookie|set-cookie|secret|token|controltoken)\s*[=:]\s*)(["'])(?!\[已遮挡\]\2)((?:\\.|[^"'\\\r\n]){2,})\2/gi;
const CLI_SECRET_FLAG = /(?<![A-Za-z0-9_-])(--?(?:password|passwd|token|secret|api[-_]?key|access[-_]?key|cookie)[= \t]+)(?!\[已遮挡\])(?:"(?:\\.|[^"\\\r\n])+"|'(?:\\.|[^'\\\r\n])+'|[^\s"',;&}\])\\]+)/gi;
const PLAIN_SECRET_KV = /(\b(?:api[_-]?key|apikey|x-api-key|x-pilot-token|x-pilot-control-token|access[_-]?token|refresh[_-]?token|client[_-]?secret|private[_-]?key|password|passwd|secret|token|controltoken|aws_secret_access_key|aws_session_token)\s*[=:]\s*)(?!\[已遮挡\])([^\s"',;&}\])\\]{4,})/gi;
const KNOWN_SECRET_PREFIX = /(?<![A-Za-z0-9_-])(?:sk-[A-Za-z0-9_-]{8,}|gh[pousr]_[A-Za-z0-9]{8,}|github_pat_[A-Za-z0-9_]{8,}|(?:AKIA|ASIA)[0-9A-Z]{16}|AIza[0-9A-Za-z_-]{20,}|xox[baprs]-[A-Za-z0-9-]{10,}|xapp-[A-Za-z0-9-]{10,}|glpat-[A-Za-z0-9_-]{10,}|hf_[A-Za-z0-9]{12,}|npm_[A-Za-z0-9]{12,}|pypi-[A-Za-z0-9_-]{16,}|(?:rk|sk)_(?:live|test)_[A-Za-z0-9]{12,}|whsec_[A-Za-z0-9]{12,})/g;
const QUERY_SECRET_PARAM = /([?&#](?:access[_-]?token|refresh[_-]?token|id[_-]?token|oauth[_-]?token|token|secret|password|passwd|authorization|auth|credential|session|sessionid|sid|cookie|set-cookie|api[_-]?key|client[_-]?secret|code|otp|state|jwt|sig|signature|key|controltoken|x-pilot-token|x-pilot-control-token)=)(?!\[已遮挡\](?:[&#\s"',}\\]|$))[^&#\s"',}\\]+/gi;
const PAIRING_URI = /\bpilot:\/\/pair\/[A-Za-z0-9_-]{8,}/gi;
const POSIX_HOME_PATH = /(?<![A-Za-z0-9_.-])(\/(?:Users|home)\/)(?!\[已遮挡\](?:[/\s"',;)\]}\\]|$))([^/\s"',;)\]}\\]+)/g;
const WIN_HOME_PATH = /([A-Za-z]:\\{1,2}Users\\{1,2})(?!\[已遮挡\](?:[\\/"'\s,;)\]}]|$))([^\\/"'\s,;)\]}]+)/gi;
const PEM_KEY = /-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----/g;
const AUTH_SCHEME_TOKEN = /\b(Bearer|Basic)\s+(?!\[已遮挡\])[A-Za-z0-9._~+/=-]{6,}/gi;
const JWT_TOKEN = /\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}(?:\.[A-Za-z0-9_-]{8,})?/g;

function escapeRegex(value) {
  return String(value).replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

/**
 * 桌面诊断深度脱敏（browser-policy 脱敏规则的严格超集且 JSON 语法安全）：
 * 覆盖 Cookie/Set-Cookie、全方案 Authorization、含空格引号密码、JSON/转义 JSON 密钥字段、
 * 内联 URL 凭据与全量敏感查询参数、pilot://pair、主流 API Key、含空格跨平台家目录与高熵运行期令牌。
 */
export function sanitizeDesktopText(value, options = {}) {
  let text = String(value ?? '');
  if (!text) return '';

  // 先替换完整 homeDir（兼容 Windows `C:\Users\John Doe` 等含空格用户名），避免通用路径正则截断后半段漏泄。
  const homeDir = options.homeDir ? String(options.homeDir) : '';
  if (homeDir && homeDir.length >= 3) {
    const escapedWin = homeDir.replace(/\\/g, '\\\\');
    text = text.replace(new RegExp(escapeRegex(homeDir), 'gi'), '~');
    if (escapedWin !== homeDir) text = text.replace(new RegExp(escapeRegex(escapedWin), 'gi'), '~');
  }

  text = text
    .replace(PEM_KEY, '[已遮挡私钥]')
    .replace(PAIRING_URI, 'pilot://pair/[已遮挡]')
    .replace(INLINE_URL_CRED, `$1${REDACTED}@`)
    .replace(AUTH_HEADER, '$1$2' + REDACTED)
    .replace(AUTH_SCHEME_TOKEN, `$1 ${REDACTED}`)
    .replace(COOKIE_HEADER, `$1$2${REDACTED}`)
    .replace(JSON_SECRET_FIELD, `$1${REDACTED}$3`)
    .replace(ESCAPED_JSON_SECRET_FIELD, `$1${REDACTED}$3`)
    .replace(ESCAPED_QUOTED_SECRET_KV, `$1$2${REDACTED}$4`)
    .replace(QUOTED_SECRET_KV, `$1$2${REDACTED}$2`)
    .replace(CLI_SECRET_FLAG, `$1${REDACTED}`)
    .replace(QUERY_SECRET_PARAM, `$1${REDACTED}`)
    .replace(PLAIN_SECRET_KV, `$1${REDACTED}`)
    .replace(JWT_TOKEN, '[已遮挡令牌]')
    .replace(KNOWN_SECRET_PREFIX, '[已遮挡密钥]')
    .replace(POSIX_HOME_PATH, `$1${REDACTED}`)
    .replace(WIN_HOME_PATH, `$1${REDACTED}`);

  const secrets = Array.isArray(options.secrets) ? options.secrets : [];
  for (const secret of secrets) {
    const literal = String(secret || '');
    if (literal.length >= 6) text = text.split(literal).join(REDACTED);
  }
  return text;
}

/** 递归脱敏任意诊断对象：值层全量脱敏，且若外部对象键名本身含凭据或敏感路径也一并清理。 */
export function sanitizeDiagnosticValue(input, options = {}, depth = 0) {
  if (depth > 16 || input == null) return input;
  if (typeof input === 'string') return sanitizeDesktopText(input, options);
  if (typeof input !== 'object') return input;
  if (Array.isArray(input)) return input.map((item) => sanitizeDiagnosticValue(item, options, depth + 1));
  const out = {};
  for (const [key, val] of Object.entries(input)) {
    const safeKey = sanitizeDesktopText(key, options);
    if (SENSITIVE_OBJECT_KEY.test(key) && typeof val === 'string' && val.length > 0) {
      out[safeKey] = REDACTED;
    } else {
      out[safeKey] = sanitizeDiagnosticValue(val, options, depth + 1);
    }
  }
  return out;
}

async function readTailLines(filePath, scrubOptions = {}, maxBytes = 32 * 1024, maxLines = 100) {
  if (!filePath) return [];
  let handle = null;
  try {
    const info = await stat(filePath);
    if (!info.isFile() || info.size === 0) return [];
    const length = Math.min(info.size, maxBytes);
    const start = Math.max(0, info.size - length);
    handle = await open(filePath, 'r');
    const buf = Buffer.alloc(length);
    const { bytesRead } = await handle.read(buf, 0, length, start);
    let raw = buf.subarray(0, bytesRead).toString('utf8');
    // 从文件中间截断读取时先丢弃可能被劈断的首行，再整块脱敏（覆盖跨行 PEM 私钥）后分行。
    if (start > 0) {
      const firstBreak = raw.indexOf('\n');
      if (firstBreak >= 0) raw = raw.slice(firstBreak + 1);
    }
    return sanitizeDesktopText(raw, scrubOptions).split(/\r?\n/).filter(Boolean).slice(-maxLines);
  } catch {
    return [];
  } finally {
    await handle?.close().catch(() => {});
  }
}

const MAX_SERVER_BUNDLE_BYTES = 5 * 1024 * 1024;

/**
 * 组装一键脱敏诊断快照（支持在线合并后端诊断包 + 后端不可用时独立离线导出）。
 */
export async function buildDesktopDiagnosticSnapshot({
  exportedAt = new Date().toISOString(),
  appVersion = 'dev',
  versions = process.versions,
  platform = process.platform,
  arch = process.arch,
  osRelease = '',
  pid = process.pid,
  uptimeSec = Math.round(process.uptime()),
  memoryUsage = null,
  workbenchOrigin = '',
  startupTiming = null,
  windowState = null,
  displays = [],
  runtimeStatus = null,
  ports = null,
  tabs = [],
  events = [],
  activeTabLogs = null,
  launchLogPath = '',
  serverExportUrl = '',
  serverTimeoutMs = 3000,
  fetchImpl = globalThis.fetch,
  scrubOptions = {}
} = {}) {
  let server = { reachable: false, status: 0, error: '未配置服务端诊断地址', bundle: null };
  if (serverExportUrl && typeof fetchImpl === 'function') {
    const controller = typeof AbortController === 'function' ? new AbortController() : null;
    const timer = controller ? setTimeout(() => controller.abort(), serverTimeoutMs) : null;
    try {
      const response = await fetchImpl(serverExportUrl, {
        cache: 'no-store',
        headers: { accept: 'application/json' },
        ...(controller ? { signal: controller.signal } : {})
      });
      if (!response?.ok) {
        server = { reachable: false, status: response?.status || 0, error: `HTTP ${response?.status || 'error'}`, bundle: null };
      } else {
        const text = await response.text();
        if (Buffer.byteLength(text, 'utf8') > MAX_SERVER_BUNDLE_BYTES) {
          server = { reachable: true, status: response.status, error: '服务端诊断包超过 5 MiB 上限，已跳过内嵌', bundle: null };
        } else {
          try {
            server = { reachable: true, status: response.status, error: '', bundle: JSON.parse(text) };
          } catch {
            server = { reachable: true, status: response.status, error: '服务端返回内容非合法 JSON', bundle: null };
          }
        }
      }
    } catch (error) {
      server = { reachable: false, status: 0, error: String(error?.message || error || '连接失败'), bundle: null };
    } finally {
      clearTimeout(timer);
    }
  }

  const launchLogTail = await readTailLines(launchLogPath, scrubOptions);
  const rawBundle = {
    schemaVersion: 1,
    sanitized: true,
    exportedAt,
    mode: server.reachable && server.bundle ? 'online' : 'offline-desktop-only',
    desktop: {
      appVersion,
      platform,
      arch,
      osRelease,
      versions: {
        electron: versions?.electron || '',
        chrome: versions?.chrome || '',
        node: versions?.node || ''
      },
      pid,
      uptimeSec,
      memoryUsage: memoryUsage ? {
        rss: memoryUsage.rss,
        heapUsed: memoryUsage.heapUsed,
        heapTotal: memoryUsage.heapTotal
      } : null,
      workbenchOrigin,
      startupTiming,
      window: windowState,
      displays: Array.isArray(displays) ? displays.map((d) => ({
        id: d.id ?? null,
        primary: Boolean(d.primary),
        scaleFactor: d.scaleFactor ?? 1,
        rotation: d.rotation ?? 0,
        bounds: d.bounds || null,
        workArea: d.workArea || null
      })) : [],
      runtimeStatus,
      ports,
      tabs: Array.isArray(tabs) ? tabs.map((t) => ({
        id: t.id,
        title: t.title || '',
        url: t.url || '',
        loading: Boolean(t.loading),
        detached: Boolean(t.detached),
        agentControlled: Boolean(t.agentControlled),
        loadError: t.loadError || ''
      })) : [],
      recentEvents: Array.isArray(events) ? events.slice(-200) : [],
      activeTabLogs: activeTabLogs || null,
      launchLogTail
    },
    server
  };

  const sanitized = sanitizeDiagnosticValue(rawBundle, scrubOptions);
  const serialized = JSON.stringify(sanitized, null, 2) + '\n';
  return { bundle: sanitized, serialized };
}

function formatUtcStamp(date = new Date()) {
  const pad = (n) => String(n).padStart(2, '0');
  return `${date.getUTCFullYear()}${pad(date.getUTCMonth() + 1)}${pad(date.getUTCDate())}-${pad(date.getUTCHours())}${pad(date.getUTCMinutes())}${pad(date.getUTCSeconds())}`;
}

/** 弹出原生保存对话框并以原子方式导出脱敏诊断快照 JSON。 */
export async function exportDesktopDiagnostics({
  showSaveDialog,
  buildSnapshot,
  now = new Date(),
  writeAtomicFn = writeFileAtomic
}) {
  const defaultPath = `pilot-desktop-diagnostics-${formatUtcStamp(now)}.json`;
  const { canceled, filePath } = await showSaveDialog({
    title: '导出脱敏诊断快照',
    defaultPath,
    filters: [{ name: 'JSON 诊断快照', extensions: ['json'] }]
  });
  if (canceled || !filePath) return { ok: true, canceled: true };
  const { bundle, serialized } = await buildSnapshot();
  await writeAtomicFn(filePath, serialized, { mode: 0o600, createDir: false });
  return { ok: true, canceled: false, path: filePath, mode: bundle.mode };
}

export const PICK_ELEMENT_CLEANUP_SCRIPT = 'try { window.__pilotPickerCleanup?.(); } catch {}';

export const PICK_ELEMENT_SCRIPT = `new Promise((resolve) => {
  try { window.__pilotPickerCleanup?.(); } catch {}
  let settled = false;
  const docEl = document.documentElement;
  const prevCursor = docEl ? docEl.style.cursor : '';
  let overlay = null;
  if (docEl) {
    docEl.style.cursor = 'crosshair';
    overlay = document.createElement('div');
    overlay.setAttribute('data-pilot-picker-overlay', '1');
    overlay.style.cssText = 'position:fixed;pointer-events:none;z-index:2147483647;border:2px solid #2563eb;background:rgba(37,99,235,0.12);border-radius:3px;box-sizing:border-box;display:none;left:0;top:0;width:0;height:0;';
    docEl.appendChild(overlay);
  }
  const cleanup = (result) => {
    if (settled) return;
    settled = true;
    document.removeEventListener('click', onClick, true);
    document.removeEventListener('keydown', onKeyDown, true);
    document.removeEventListener('mousemove', onMouseMove, true);
    if (docEl) docEl.style.cursor = prevCursor;
    if (overlay && overlay.parentNode) overlay.parentNode.removeChild(overlay);
    if (window.__pilotPickerCleanup === cancel) delete window.__pilotPickerCleanup;
    resolve(result);
  };
  const cancel = () => cleanup({ ok: false, canceled: true });
  const targetElement = (node) => (node && node.nodeType === 1 ? node : node?.parentElement || null);
  const onMouseMove = (event) => {
    if (!overlay) return;
    const el = targetElement(event.target);
    if (!el || typeof el.getBoundingClientRect !== 'function') {
      overlay.style.display = 'none';
      return;
    }
    const rect = el.getBoundingClientRect();
    if (!rect || rect.width <= 0 || rect.height <= 0) {
      overlay.style.display = 'none';
      return;
    }
    overlay.style.left = rect.left + 'px';
    overlay.style.top = rect.top + 'px';
    overlay.style.width = rect.width + 'px';
    overlay.style.height = rect.height + 'px';
    overlay.style.display = 'block';
  };
  const onKeyDown = (event) => {
    if (!event.isTrusted || event.key !== 'Escape') return;
    event.preventDefault();
    event.stopPropagation();
    event.stopImmediatePropagation?.();
    cleanup({ ok: false, canceled: true });
  };
  const onClick = (event) => {
    if (!event.isTrusted) return;
    event.preventDefault();
    event.stopPropagation();
    event.stopImmediatePropagation?.();
    const el = targetElement(event.target) || event.target;
    const tag = el && el.tagName ? el.tagName.toLowerCase() : 'unknown';
    const text = el ? String(el.innerText || el.value || '').replace(/\\s+/g, ' ').trim().slice(0, 180) : '';
    const selector = el && el.id
      ? '#' + (typeof CSS !== 'undefined' && typeof CSS.escape === 'function' ? CSS.escape(el.id) : el.id)
      : tag;
    cleanup({
      ok: true,
      text: [
        '页面元素：' + tag + (text ? ' 文本 ' + JSON.stringify(text) : ''),
        '选择器：' + selector
      ].join('\\n')
    });
  };
  window.__pilotPickerCleanup = cancel;
  document.addEventListener('mousemove', onMouseMove, true);
  document.addEventListener('keydown', onKeyDown, true);
  document.addEventListener('click', onClick, true);
})`;

function detachContentsListener(contents, eventName, handler) {
  if (!contents) return;
  if (typeof contents.removeListener === 'function') contents.removeListener(eventName, handler);
  else if (typeof contents.off === 'function') contents.off(eventName, handler);
}

/**
 * 隔离世界元素拾取控制器：
 * 按标签页去重防重入，支持 Escape 取消、主框架导航/销毁/崩溃及超时自动清理，
 * 确保页面监听器不泄漏且 IPC Promise 永不永久挂起。
 */
export function createElementPicker({ worldId = 999, timeoutMs = 60_000 } = {}) {
  const active = new Map();

  function runRemoteCleanup(contents) {
    if (!contents || contents.isDestroyed?.()) return;
    try {
      const pending = contents.executeJavaScriptInIsolatedWorld?.(worldId, [{ code: PICK_ELEMENT_CLEANUP_SCRIPT }]);
      pending?.catch?.(() => {});
    } catch {
      // 页面销毁或导航切换瞬间忽略清理异常
    }
  }

  function cancel(tab, { runRemote = true } = {}) {
    const entry = active.get(tab);
    if (!entry) return false;
    entry.abort(runRemote);
    return true;
  }

  function cancelAll() {
    for (const tab of [...active.keys()]) cancel(tab, { runRemote: true });
  }

  function pick(tab) {
    const contents = tab?.view?.webContents;
    if (!tab || !contents || contents.isDestroyed?.()) {
      return Promise.resolve({ ok: false, error: '没有打开的页面' });
    }
    // 同一标签页重复发起拾取前先干净取消上一轮，避免监听器叠加。
    if (active.has(tab)) cancel(tab, { runRemote: false });

    return new Promise((resolve) => {
      let settled = false;
      let timer = null;

      const finish = (result) => {
        if (settled) return;
        settled = true;
        if (timer) {
          clearTimeout(timer);
          timer = null;
        }
        detachContentsListener(contents, 'did-start-navigation', onNavigate);
        detachContentsListener(contents, 'destroyed', onDestroyed);
        detachContentsListener(contents, 'render-process-gone', onRenderGone);
        if (active.get(tab) === session) active.delete(tab);
        resolve(result);
      };

      const abort = (runRemote = true) => {
        if (settled) return;
        if (runRemote) runRemoteCleanup(contents);
        finish({ ok: false, canceled: true });
      };

      const onNavigate = (details, _url, legacyIsInPlace, legacyIsMainFrame) => {
        const isSameDocument = Boolean(details?.isSameDocument ?? legacyIsInPlace);
        const isMainFrame = details?.isMainFrame ?? legacyIsMainFrame;
        if (isMainFrame === false || isSameDocument) return;
        abort(true);
      };
      const onDestroyed = () => abort(false);
      const onRenderGone = () => abort(false);

      const session = { abort };
      active.set(tab, session);

      contents.on?.('did-start-navigation', onNavigate);
      contents.on?.('destroyed', onDestroyed);
      contents.on?.('render-process-gone', onRenderGone);

      if (timeoutMs > 0) {
        timer = setTimeout(() => abort(true), timeoutMs);
        timer.unref?.();
      }

      try { contents.focus?.(); } catch { /* 忽略无法聚焦场景 */ }

      let execution;
      try {
        execution = Promise.resolve(
          contents.executeJavaScriptInIsolatedWorld(worldId, [{ code: PICK_ELEMENT_SCRIPT }])
        );
      } catch (error) {
        if (contents.isDestroyed?.()) {
          finish({ ok: false, canceled: true });
        } else {
          runRemoteCleanup(contents);
          finish({ ok: false, error: String(error?.message || error) });
        }
        return;
      }

      execution
        .then((result) => {
          if (settled) return;
          if (typeof result === 'string') {
            finish({ ok: true, text: result });
          } else if (result && result.ok && typeof result.text === 'string') {
            finish({ ok: true, text: result.text });
          } else {
            finish({ ok: false, canceled: true });
          }
        })
        .catch((error) => {
          if (settled) return;
          if (contents.isDestroyed?.()) {
            finish({ ok: false, canceled: true });
            return;
          }
          runRemoteCleanup(contents);
          finish({ ok: false, error: String(error?.message || error) });
        });
    });
  }

  return {
    pick,
    cancel,
    cancelAll,
    isActive: (tab) => active.has(tab)
  };
}

/**
 * 桌面主进程未捕获异常处理器：
 * - unhandledRejection：记录诊断并按节流提示，不强行终止进程；
 * - uncaughtException：主进程状态可能已损坏，记录诊断、提示用户、去重触发受控关机并以退出码 1 退出，绝不带病运行。
 */
export function createMainProcessErrorHandler({
  onRecord = () => {},
  onWriteLog = () => {},
  onShowDialog = () => {},
  onShutdown = () => Promise.resolve(),
  onExit = () => {},
  now = () => Date.now(),
  throttleMs = 15_000,
  forceExitMs = 3_500,
  smoke = false
} = {}) {
  let lastReportAt = -Infinity;
  let fatalHandling = false;

  function report(kind, error, { forceDialog = false } = {}) {
    const detail = error && error.stack ? String(error.stack) : String(error);
    try { onRecord(kind, detail); } catch (recordError) { void recordError; }
    try { onWriteLog(`[${new Date(now()).toISOString()}] ${kind}: ${detail}\n`); } catch (logError) { void logError; }
    const ts = now();
    if (smoke || (!forceDialog && ts - lastReportAt < throttleMs)) return;
    lastReportAt = ts;
    try {
      const summary = error && error.message ? String(error.message) : String(error);
      onShowDialog(kind, summary);
    } catch (dialogError) { void dialogError; }
  }

  return {
    handleUnhandledRejection(error) {
      report('unhandledRejection', error);
    },
    handleUncaughtException(error) {
      report('uncaughtException', error, { forceDialog: !fatalHandling });
      if (fatalHandling) return;
      fatalHandling = true;
      let exited = false;
      const exitOnce = () => {
        if (exited) return;
        exited = true;
        onExit(1);
      };
      const watchdog = setTimeout(exitOnce, forceExitMs);
      watchdog.unref?.();
      Promise.resolve()
        .then(() => onShutdown('uncaughtException'))
        .catch(() => {})
        .finally(() => {
          clearTimeout(watchdog);
          exitOnce();
        });
    },
    isFatalHandling: () => fatalHandling
  };
}

/**
 * 主进程 IDE 调试态：只在状态变化时重建原生菜单。
 * 调试中 F5 归 Debug Resume，菜单若仍声明 F5 加速器会抢在 before-input-event 之前触发刷新；
 * 反过来若退出调试后不恢复，F5 与菜单项会永久失效。
 */
export function createIdeDebugState(apply) {
  let active = false;
  return {
    get: () => active,
    set(next) {
      const value = Boolean(next);
      if (value === active) return false;
      active = value;
      apply?.();
      return true;
    }
  };
}
