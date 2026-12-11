import { isImeComposing } from './ime-guard.js';
import type { BrowserTabItem } from '../api.js';
import type { BrowserActionEvent, BrowserHandoff, BrowserLane, BrowserStatus } from '../types/api.js';
import type { ChangeFile } from '../types/core.js';
import type { CommandTask, MirrorState, UiState } from '../types/store.js';

export type BrowserOverlayUiState = Partial<UiState> & { workspaceDialogOpen?: boolean };

export const HANDOFF_KIND_LABELS: Record<string, string> = {
  auth: '登录 / MFA',
  captcha: '人机验证',
  payment: '支付确认',
  manual: '人工协助'
};

const BROWSER_STATUS_LABELS: Record<string, string> = {
  ok: '成功',
  success: '成功',
  succeeded: '成功',
  passed: '已通过',
  pass: '已通过',
  completed: '已完成',
  done: '已完成',
  failed: '失败',
  fail: '失败',
  error: '异常',
  blocked: '已拦截',
  denied: '已拒绝',
  rejected: '已拒绝',
  canceled: '已取消',
  cancelled: '已取消',
  timeout: '已超时',
  timed_out: '已超时',
  running: '执行中',
  in_progress: '执行中',
  pending: '等待中',
  waiting: '等待中',
  paused: '已暂停',
  handoff: '待人工接管',
  skipped: '已跳过',
  warning: '告警',
  warn: '告警'
};

const INTERNAL_MARKER_PATH_RE = /^\/marker\/[a-z0-9_-]+$/i;

export interface RectBox {
  left: number;
  top: number;
  width: number;
  height: number;
}

export interface ContainedImageRect extends RectBox {
  offsetX: number;
  offsetY: number;
}

export interface WorkspaceBrowserEntry {
  key: string;
  kind: 'url' | 'preview';
  title: string;
  subtitle: string;
  url?: string;
  path?: string;
}

export interface MirrorKeyInput {
  key?: string;
  code?: string;
  ctrlKey?: boolean;
  metaKey?: boolean;
  altKey?: boolean;
  shiftKey?: boolean;
  isComposing?: boolean;
  keyCode?: number;
  getModifierState?: (keyArg: 'AltGraph') => boolean;
}

export type MirrorKeyCommand = { key: string } | { text: string };

const SELF_LOOP_TITLES = new Set(['Pilot · 本地编码代理', 'Pilot 工作台']);
const SELF_LOOP_HOSTS = new Set(['localhost', '127.0.0.1', '::1']);
const MIRROR_SPECIAL_KEYS = new Set([
  'Enter', 'Backspace', 'Delete', 'Tab', 'Escape',
  'Home', 'End', 'PageUp', 'PageDown',
  'ArrowUp', 'ArrowDown', 'ArrowLeft', 'ArrowRight'
]);
const MIRROR_EDIT_CHORDS = new Set(['a', 'c', 'v', 'x', 'z']);

/** 计算 object-fit: contain 图片在容器坐标系与视口坐标系中的真实渲染矩形。 */
export function containedImageRect(
  box: RectBox,
  naturalWidth: number,
  naturalHeight: number
): ContainedImageRect {
  const baseLeft = Number.isFinite(box.left) ? box.left : 0;
  const baseTop = Number.isFinite(box.top) ? box.top : 0;
  if (
    !Number.isFinite(box.left) || !Number.isFinite(box.top)
    || !Number.isFinite(box.width) || !Number.isFinite(box.height)
    || !Number.isFinite(naturalWidth) || !Number.isFinite(naturalHeight)
    || box.width <= 0 || box.height <= 0 || naturalWidth <= 0 || naturalHeight <= 0
  ) {
    return { left: baseLeft, top: baseTop, width: 0, height: 0, offsetX: 0, offsetY: 0 };
  }
  const boxRatio = box.width / box.height;
  const imgRatio = naturalWidth / naturalHeight;
  let width: number;
  let height: number;
  let offsetX = 0;
  let offsetY = 0;
  if (imgRatio > boxRatio) {
    width = box.width;
    height = box.width / imgRatio;
    offsetY = (box.height - height) / 2;
  } else {
    height = box.height;
    width = box.height * imgRatio;
    offsetX = (box.width - width) / 2;
  }
  return {
    left: baseLeft + offsetX,
    top: baseTop + offsetY,
    width,
    height,
    offsetX,
    offsetY
  };
}

/** 将视口指针坐标映射到目标视口坐标；始终用图片自然尺寸算 contain 区域，黑边区返回 null（除非开启 clamp）。 */
export function clientPointToViewport(
  clientX: number,
  clientY: number,
  box: RectBox,
  naturalWidth: number,
  naturalHeight: number,
  options?: { clamp?: boolean; viewportWidth?: number; viewportHeight?: number }
): { x: number; y: number } | null {
  if (!Number.isFinite(clientX) || !Number.isFinite(clientY)) return null;
  const rendered = containedImageRect(box, naturalWidth, naturalHeight);
  if (rendered.width <= 0 || rendered.height <= 0) return null;
  if (
    !options?.clamp
    && (clientX < rendered.left
      || clientX > rendered.left + rendered.width
      || clientY < rendered.top
      || clientY > rendered.top + rendered.height)
  ) {
    return null;
  }
  const relX = Math.max(0, Math.min(1, (clientX - rendered.left) / rendered.width));
  const relY = Math.max(0, Math.min(1, (clientY - rendered.top) / rendered.height));
  const targetWidth = options?.viewportWidth && Number.isFinite(options.viewportWidth) && options.viewportWidth > 0
    ? options.viewportWidth
    : naturalWidth;
  const targetHeight = options?.viewportHeight && Number.isFinite(options.viewportHeight) && options.viewportHeight > 0
    ? options.viewportHeight
    : naturalHeight;
  return {
    x: Math.round(relX * targetWidth),
    y: Math.round(relY * targetHeight)
  };
}

/** 人在地址栏输入的地址。本机没写协议时用 http，其它主机用 https。 */
export function userPageUrl(input: unknown) {
  const text = String(input || '').trim();
  if (!text) return null;
  const hasScheme = /^[a-z][a-z0-9+.-]*:\/\//i.test(text);
  let url;
  try {
    url = new URL(hasScheme ? text : `http://${text}`);
  } catch {
    return null;
  }
  if (url.protocol !== 'http:' && url.protocol !== 'https:') return null;
  if (!hasScheme) {
    const host = url.hostname.replace(/^\[|\]$/g, '');
    const local = host === 'localhost' || host.endsWith('.localhost')
      || host === '127.0.0.1' || host === '::1' || /^127\.\d+\.\d+\.\d+$/.test(host);
    if (!local) url.protocol = 'https:';
  }
  return url.href;
}

function normalizedOrigin(raw: string | null | undefined): string {
  const text = String(raw || '').trim();
  if (!text) return '';
  try {
    const parsed = new URL(text);
    return parsed.protocol === 'http:' || parsed.protocol === 'https:' ? parsed.origin : '';
  } catch {
    return '';
  }
}

/** 仅识别本地桌面壳体使用的回环 HTTP 占位标记页，绝不误伤外部站点的 `/marker/...` 路径。 */
export function isInternalMarkerUrl(rawUrl: unknown): boolean {
  const urlText = String(rawUrl || '').trim();
  if (!urlText) return false;
  let parsed: URL;
  try {
    parsed = new URL(urlText);
  } catch {
    return false;
  }
  if (parsed.protocol !== 'http:') return false;
  const host = parsed.hostname.replace(/^\[|\]$/g, '').toLowerCase();
  if (!SELF_LOOP_HOSTS.has(host)) return false;
  return INTERNAL_MARKER_PATH_RE.test(parsed.pathname);
}

/** 任意模态框、全屏/独立浮层或展开审阅视图打开时返回 true，供桌面端及时隐藏原生 WebContentsView。 */
export function hasActiveBrowserOverlay(ui: BrowserOverlayUiState | null | undefined): boolean {
  if (!ui) return false;
  return Boolean(
    ui.settingsOpen
    || ui.paletteOpen
    || ui.picker
    || ui.projectEditor
    || ui.skillsInstall
    || ui.checkpointDialog
    || ui.confirm
    || ui.workspaceConflict
    || ui.sandboxModal
    || ui.exportCopy != null
    || ui.shortcutsOpen
    || ui.mobileConnectionOpen
    || ui.notificationsOpen
    || ui.schedulesOpen
    || ui.recurringOpen
    || ui.ideasOpen
    || ui.resultsOpen
    || ui.searchOpen
    || ui.reviewExpanded
    || ui.workspaceDialogOpen
  );
}

/** 将浏览器操作留证与录像回放中的原始英文状态映射为可读中文标签。 */
export function formatBrowserStatusLabel(status: string | null | undefined): string {
  const raw = String(status || '').trim();
  if (!raw) return '';
  const key = raw.toLowerCase().replace(/[\s-]+/g, '_');
  return BROWSER_STATUS_LABELS[key] || raw;
}

/** 为浏览器操作留证状态匹配语义 StatusPill 色调。 */
export function browserStatusTone(status: string | null | undefined): 'ok' | 'danger' | 'warn' | 'info' | 'neutral' {
  const key = String(status || '').trim().toLowerCase().replace(/[\s-]+/g, '_');
  if (key === 'ok' || key === 'success' || key === 'succeeded' || key === 'passed' || key === 'pass' || key === 'completed' || key === 'done') {
    return 'ok';
  }
  if (key === 'error' || key === 'failed' || key === 'fail' || key === 'blocked' || key === 'denied' || key === 'rejected' || key === 'timeout' || key === 'timed_out') {
    return 'danger';
  }
  if (key === 'warning' || key === 'warn' || key === 'paused' || key === 'handoff' || key === 'pending' || key === 'waiting') {
    return 'warn';
  }
  if (key === 'running' || key === 'in_progress') {
    return 'info';
  }
  return 'neutral';
}

export function isSelfOrInternalBrowserUrl(
  rawUrl: unknown,
  rawTitle?: unknown,
  currentOrigin?: string | null
): boolean {
  const urlText = String(rawUrl || '').trim();
  if (!urlText) return true;
  const lower = urlText.toLowerCase();
  if (
    isInternalMarkerUrl(urlText)
    || lower.startsWith('about:')
    || lower.startsWith('data:')
    || lower.startsWith('javascript:')
  ) {
    return true;
  }
  const title = String(rawTitle || '').trim();
  if (SELF_LOOP_TITLES.has(title) || title.startsWith('Pilot · 本地编码代理')) {
    return true;
  }
  let parsed: URL;
  try {
    parsed = new URL(urlText);
  } catch {
    return true;
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    return true;
  }
  const host = parsed.hostname.replace(/^\[|\]$/g, '').toLowerCase();
  const port = parsed.port || (parsed.protocol === 'https:' ? '443' : '80');
  if (SELF_LOOP_HOSTS.has(host) && port === '9999') {
    return true;
  }
  const origin = normalizedOrigin(currentOrigin);
  if (origin && parsed.origin === origin) {
    return true;
  }
  return false;
}

/** 前端防御性自环过滤：拦截工作台自身、9999 端口、内部协议与占位标记页。 */
export function filterDisplayRecents<T extends { url?: string | null; title?: string | null }>(
  recents: readonly T[] | null | undefined,
  currentOrigin?: string | null
): T[] {
  if (!Array.isArray(recents) || !recents.length) return [];
  const seen = new Set<string>();
  const out: T[] = [];
  for (const item of recents) {
    if (!item || typeof item !== 'object') continue;
    const rawUrl = String(item.url || '').trim();
    if (!rawUrl || seen.has(rawUrl)) continue;
    if (isSelfOrInternalBrowserUrl(rawUrl, item.title, currentOrigin)) continue;
    seen.add(rawUrl);
    out.push(item);
  }
  return out;
}

/** 从运行中的本地服务命令、活跃页面与工作区 HTML 变更中提取优先入口，并过滤自环地址。 */
export function extractWorkspaceBrowserEntries(options: {
  commandTasks?: readonly CommandTask[] | null;
  changedFiles?: readonly ChangeFile[] | null;
  mirrorUrl?: string | null;
  mirrorTitle?: string | null;
  currentOrigin?: string | null;
}): WorkspaceBrowserEntry[] {
  const entries: WorkspaceBrowserEntry[] = [];
  const seenUrls = new Set<string>();
  const origin = options.currentOrigin ?? null;

  const pushUrl = (rawUrl: string, title: string) => {
    const normalized = userPageUrl(rawUrl);
    if (!normalized || seenUrls.has(normalized)) return;
    if (isSelfOrInternalBrowserUrl(normalized, title, origin)) return;
    seenUrls.add(normalized);
    let subtitle = normalized;
    try { subtitle = new URL(normalized).host; } catch { /* ignore */ }
    entries.push({ key: `url:${normalized}`, kind: 'url', title: title || subtitle, subtitle, url: normalized });
  };

  if (options.mirrorUrl) {
    pushUrl(options.mirrorUrl, options.mirrorTitle || '当前活动页面');
  }

  for (const task of options.commandTasks || []) {
    const status = String(task?.status || '').trim().toUpperCase();
    if (status !== 'RUNNING' && status !== 'STOPPING') continue;
    const rawText = String(task?.command || '').trim();
    if (!rawText) continue;
    const explicitUrls = rawText.match(/https?:\/\/(?:localhost|127\.0\.0\.1|\[::1\]):\d{2,5}(?:\/[^\s'"]*)?/gi) || [];
    for (const match of explicitUrls) {
      pushUrl(match, '本地运行服务');
    }
    if (!explicitUrls.length) {
      const portMatch = rawText.match(/(?:--port[=\s]+|-p\s+)(\d{2,5})\b/);
      if (portMatch?.[1]) {
        pushUrl(`http://localhost:${portMatch[1]}/`, '本地开发服务');
      } else if (/\bvite\b/i.test(rawText)) {
        pushUrl('http://localhost:5173/', 'Vite 开发服务器');
      }
    }
  }

  for (const file of options.changedFiles || []) {
    const path = String(file?.path || '').trim();
    if (!path || file?.status === 'D' || !/\.(html?|xhtml)$/i.test(path)) continue;
    const name = path.split(/[\\/]/).pop() || path;
    entries.push({
      key: `preview:${path}`,
      kind: 'preview',
      title: name,
      subtitle: `${path} · 在预览中打开`,
      path
    });
    if (entries.length >= 4) break;
  }

  return entries.slice(0, 4);
}

/** 映射 Web 远端页面按键指令；支持 Delete/Home/End/PageUp/PageDown/Space 与跨平台 Ctrl/Meta 编辑键。 */
export function resolveMirrorKeyCommand(event: MirrorKeyInput | null | undefined): MirrorKeyCommand | null {
  if (!event || isImeComposing(event) || event.getModifierState?.('AltGraph')) {
    return null;
  }
  const key = String(event.key || '');
  if (!key || event.altKey) return null;
  if (event.metaKey || event.ctrlKey) {
    const lower = key.toLowerCase();
    if (!MIRROR_EDIT_CHORDS.has(lower)) return null;
    if (event.shiftKey && lower === 'z') {
      return { key: 'ControlOrMeta+Shift+z' };
    }
    return { key: `ControlOrMeta+${lower}` };
  }
  if (key === ' ' || event.code === 'Space') {
    return { key: 'Space' };
  }
  if (MIRROR_SPECIAL_KEYS.has(key)) {
    return { key };
  }
  if ([...key].length === 1) {
    return { text: key };
  }
  return null;
}

/** 浏览器 SSE 状态更新：覆盖导航、加载与历史可用态、实时动作、子代理泳道、接管请求与证据计数。 */
export function browserStateUpdate(
  kind: string,
  payload: unknown,
  current?: Partial<MirrorState>
): Partial<MirrorState> {
  if (kind === 'closed') {
    const reset: Partial<MirrorState> = {
      mode: 'closed',
      paused: false,
      agentControlled: false,
      controlStatus: '',
      loading: false,
      canGoBack: false,
      canGoForward: false,
      title: ''
    };
    if (current?.backendMode) reset.backendMode = '';
    if (current?.pageOverlay) reset.pageOverlay = false;
    if (current?.tabs?.length) reset.tabs = [];
    if (current?.activeTabId) reset.activeTabId = '';
    return reset;
  }
  if (!payload || typeof payload !== 'object' || Array.isArray(payload)) {
    return {};
  }
  const data = payload as Record<string, unknown>;
  const modePatch: Partial<MirrorState> = {
    ...(typeof data.backendMode === 'string' && data.backendMode ? { backendMode: data.backendMode } : {}),
    ...(typeof data.pageOverlay === 'boolean' ? { pageOverlay: data.pageOverlay } : {})
  };
  if (kind === 'action') {
    return { ...modePatch, lastAction: data as unknown as BrowserActionEvent };
  }
  if (kind === 'tabs') {
    const update: Partial<MirrorState> = { ...modePatch };
    if (Array.isArray(data.tabs)) update.tabs = data.tabs as BrowserTabItem[];
    if (typeof data.activeTabId === 'string') update.activeTabId = data.activeTabId;
    return update;
  }
  if (kind === 'control-state') {
    const active = Boolean(data.agentControlled);
    return {
      ...modePatch,
      agentControlled: active,
      controlStatus: active && typeof data.controlStatus === 'string' ? data.controlStatus : ''
    };
  }
  if (kind === 'control-stopped') {
    const stopped: Partial<MirrorState> = { ...modePatch, agentControlled: false, controlStatus: '', paused: true };
    if (current?.pageOverlay) stopped.pageOverlay = false;
    return stopped;
  }
  if (kind === 'evidence') {
    return {
      evidenceCount: (current?.evidenceCount ?? 0) + 1,
      evidenceVersion: (current?.evidenceVersion ?? 0) + 1
    };
  }
  if (kind === 'handoff') {
    if (Array.isArray(data.pending)) {
      return { handoffs: data.pending as BrowserHandoff[] };
    }
    if (data.handoff && typeof data.handoff === 'object') {
      return { handoffs: [data.handoff as BrowserHandoff] };
    }
    return {};
  }
  if (!['nav', 'state', 'status'].includes(kind)) {
    return {};
  }
  const update: Partial<MirrorState> = { ...modePatch };
  if (typeof data.url === 'string' && data.url) {
    update.url = data.url;
  }
  if (kind === 'nav' && update.url && update.url !== 'about:blank') {
    update.mode = 'live';
  }
  if (typeof data.canGoBack === 'boolean') update.canGoBack = data.canGoBack;
  if (typeof data.canGoForward === 'boolean') update.canGoForward = data.canGoForward;
  if (typeof data.loading === 'boolean') update.loading = data.loading;
  if (typeof data.title === 'string') update.title = data.title;
  if (kind === 'state' || kind === 'status') {
    if (typeof data.headless === 'boolean') update.headless = data.headless;
    if (typeof data.paused === 'boolean') update.paused = data.paused;
    if (typeof data.agentControlled === 'boolean') update.agentControlled = data.agentControlled;
    if (typeof data.controlStatus === 'string') update.controlStatus = data.controlStatus;
    if (typeof data.activeLane === 'string') update.activeLane = data.activeLane;
    if (Array.isArray(data.lanes)) update.lanes = data.lanes as BrowserLane[];
    if (Array.isArray(data.handoffs)) update.handoffs = data.handoffs as BrowserHandoff[];
    if (typeof data.evidenceCount === 'number') update.evidenceCount = data.evidenceCount;
  }
  return update;
}

export type DesktopBrowserViewPreference = 'auto' | 'desktop' | 'mirror';

interface DesktopLiveMirrorDecisionInput {
  mirror?: Partial<MirrorState> | null;
  browserStatus?: Partial<BrowserStatus> | null;
  activeDesktopControlled?: boolean;
  activeDesktopHasPage?: boolean;
  sessionId?: string | null;
  preference?: DesktopBrowserViewPreference;
}

/** 判断是否存在活跃的非桌面 Playwright 实时镜像会话（如外网隔离会话、子代理泳道、外部 Chrome CDP 或无 CDP 本地会话）。 */
export function hasLiveMirrorSession(input: Omit<DesktopLiveMirrorDecisionInput, 'preference'>): boolean {
  const mirror = input.mirror;
  if (!mirror || mirror.mode === 'closed') return Boolean(input.browserStatus?.externalCdp);
  if (input.browserStatus?.externalCdp) return true;
  const backendMode = String(mirror.backendMode || '');
  if (backendMode === 'desktop') return false;
  const activeLane = String(mirror.activeLane || '');
  const sessionId = String(input.sessionId || '');
  if (activeLane && sessionId && activeLane !== sessionId) return true;
  const hasRealUrl = Boolean(mirror.url && mirror.url !== 'about:blank' && !isInternalMarkerUrl(mirror.url));
  if (backendMode && backendMode !== 'desktop') {
    return Boolean(mirror.agentControlled || mirror.mode === 'live' || hasRealUrl);
  }
  return Boolean(mirror.agentControlled && !input.activeDesktopControlled);
}

/** 决定桌面端浏览器面板应展示实时镜像画布还是 Electron 原生 WebContentsView 标签。 */
export function shouldUseDesktopLiveMirror(input: DesktopLiveMirrorDecisionInput): boolean {
  const preference = input.preference || 'auto';
  if (preference === 'desktop') return false;
  if (preference === 'mirror') return true;
  // 用户正在桌面标签浏览真实页面时，后台子代理不得打断或抢走当前画面；仅保留顶栏状态按钮供随时切换旁观。
  if (input.activeDesktopHasPage && !input.activeDesktopControlled) return false;
  return hasLiveMirrorSession(input);
}

export interface ScreenshotFeedbackInput {
  url?: string;
  title?: string;
  action?: string;
  x: number;
  y: number;
  width?: number;
  height?: number;
  naturalWidth?: number;
  naturalHeight?: number;
  note?: string;
}

/** 把用户在截图上的点选/框选坐标整理成可插入输入框的结构化定位引用。 */
export function formatScreenshotFeedback(input: ScreenshotFeedbackInput): string {
  const x = Math.max(0, Math.round(input.x));
  const y = Math.max(0, Math.round(input.y));
  const w = input.width ? Math.max(0, Math.round(input.width)) : 0;
  const h = input.height ? Math.max(0, Math.round(input.height)) : 0;
  const nw = input.naturalWidth && input.naturalWidth > 0 ? input.naturalWidth : 0;
  const nh = input.naturalHeight && input.naturalHeight > 0 ? input.naturalHeight : 0;
  const area = w > 4 && h > 4 ? `框选区域 (${x}, ${y}) 尺寸 ${w}×${h}px` : `点击位置 (${x}, ${y})px`;
  const ratio = nw && nh
    ? `（约画面 ${Math.round((x / nw) * 100)}%, ${Math.round((y / nh) * 100)}%`
      + (w > 4 && h > 4 ? `，宽高 ${Math.round((w / nw) * 100)}%×${Math.round((h / nh) * 100)}%` : '')
      + '）'
    : '';
  const target = [input.title, input.url].filter(Boolean).join(' · ') || input.action || '浏览器截图';
  const noteLine = input.note && input.note.trim() ? `\n说明：${input.note.trim()}` : '';
  return `\n> 截图定位反馈（${target}）\n> ${area}${ratio}${noteLine}\n\n`;
}
