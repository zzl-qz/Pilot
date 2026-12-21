// 浏览器 sidecar 公共常量与纯工具函数（从 browser-sidecar 拆出，零运行时全局状态）。
import { closeSync, openSync, readSync } from 'node:fs';
import { loopbackOrigin, sanitizeDiagnosticText, sanitizeDiagnosticUrl, sensitivePageUrl, sensitiveRulesFromEnv } from './browser-policy.mjs';

const SENSITIVE_RULES = sensitiveRulesFromEnv();

const MAX_LOG_ENTRIES = 300;
const MAX_SNAPSHOT_CHARS = 24000;
const MAX_SNAPSHOT_NODES = 600;
const MAX_AUDIT_NODES = 2500;
const MAX_AUDIT_ISSUES_PER_CATEGORY = 5;
const ACTION_TIMEOUT_MS = 8000;
const NAVIGATION_TIMEOUT_MS = 30000;
const MAX_SCREENSHOT_BYTES = 4 * 1024 * 1024;
const SENSITIVE_MASK_COLOR = '#171717';
const SENSITIVE_FIELD_KEYWORDS = ['password', 'token', 'csrf', 'secret', 'otp', 'card', 'cvv', 'cvc', 'security', 'ssn'];
const SENSITIVE_FIELD_PATTERN_SOURCE = ['one-time-code', ...SENSITIVE_FIELD_KEYWORDS].join('|');
const SENSITIVE_FIELD_SELECTOR = [
  'input[type="password"]',
  'input[autocomplete*="password" i]',
  'input[autocomplete="one-time-code" i]',
  'input[autocomplete^="cc-" i]',
  ...SENSITIVE_FIELD_KEYWORDS.flatMap((kw) => [
    `input[name*="${kw}" i]`, `input[id*="${kw}" i]`,
    `textarea[name*="${kw}" i]`, `textarea[id*="${kw}" i]`
  ]),
  '[data-sensitive]'
].join(',');
const AGENT_OVERLAY_STYLE = '[data-pilot-agent-overlay] { visibility: hidden !important; }';
const DEFAULT_VIEWPORT = Object.freeze({ width: 1280, height: 800 });
const DEFAULT_MIRROR_WIDTH = 1280;
const DEFAULT_MIRROR_QUALITY = 78;
const CAPTCHA_FRAME_URL_RE = /recaptcha|hcaptcha|challenges\.cloudflare\.com|turnstile|arkoselabs|funcaptcha|geetest|altcha/i;
const CUSTOM_OPTION_SELECTOR = [
  '[role="option"]',
  '[role="menuitem"]',
  '[role="listbox"] li',
  '.ant-select-item-option',
  '.el-select-dropdown__item',
  '[data-radix-collection-item]'
].join(', ');
const DEVICE_VIEWPORTS = Object.freeze({
  desktop: Object.freeze({ width: 1440, height: 840 }),
  tablet: Object.freeze({ width: 768, height: 840 }),
  mobile: Object.freeze({ width: 390, height: 840 })
});

function sensitiveMessage(page, detail, suffix = '请由用户完成验证或确认页面状态后继续。') {
  if (!sensitivePageUrl(page.url(), SENSITIVE_RULES)) return null;
  return `敏感登录或支付页面${detail}（${sanitizeDiagnosticUrl(page.url())}）。${suffix}`;
}

function safeRequestFrame(request) {
  try {
    return typeof request?.frame === 'function' ? request.frame() : null;
  } catch {
    return null;
  }
}

function isTopLevelNavigationRequest(request, currentSession) {
  if (!request || typeof request.isNavigationRequest !== 'function' || !request.isNavigationRequest()) {
    return false;
  }
  const frame = safeRequestFrame(request);
  // Playwright 对新建弹窗/target="_blank" 首次导航请求调用 request.frame() 会抛错（帧尚未创建），此时必然属于顶层导航。
  if (!frame) return true;
  if (frame === currentSession?.page?.mainFrame?.()) return true;
  return typeof frame.parentFrame === 'function' && frame.parentFrame() === null;
}

function pushLimited(list, entry) {
  list.push(entry);
  if (list.length > MAX_LOG_ENTRIES) list.shift();
}

function registerLocalTab(session, page, { activate = true } = {}) {
  if (!session || session.desktop || !page) return null;
  session.tabs ||= new Map();
  session.pageToTabId ||= new WeakMap();
  const existingId = session.pageToTabId.get(page);
  if (existingId && session.tabs.has(existingId)) {
    if (activate) session.activeTabId = existingId;
    return existingId;
  }
  session.tabSeq = (session.tabSeq || 0) + 1;
  const tabId = `tab-${session.tabSeq}`;
  session.tabs.set(tabId, page);
  session.pageToTabId.set(page, tabId);
  if (activate || !session.activeTabId) session.activeTabId = tabId;
  return tabId;
}

export function activePageTabId(session) {
  return session.desktopTabId || session.pageToTabId?.get(session.page) || session.activeTabId;
}

export function invalidateSnapshot(session) {
  session.refPage = null;
  session.refFrames = {};
  session.refFingerprints = {};
  session.crossFrames = {};
  session.lastSnapshotUrl = null;
  session.lastSnapshotItems = null;
  session.lastSubtreeHashes = null;
}

function isHttpPage(page) {
  if (!page || page.isClosed()) return false;
  try {
    const parsed = new URL(String(page.url() || ''));
    return parsed.protocol === 'http:' || parsed.protocol === 'https:';
  } catch {
    return false;
  }
}

function syncExternalTabs(session) {
  if (!session || !session.external || !session.context) return;
  const pages = typeof session.context.pages === 'function' ? session.context.pages() : [];
  session.adoptedPages ||= new WeakSet();
  for (const p of pages) {
    if (!p || p.isClosed()) continue;
    if (isHttpPage(p) || p === session.page) {
      const existingId = session.pageToTabId?.get(p);
      if (!existingId || !session.tabs?.has(existingId)) {
        if (!session.ownedPages?.has(p)) session.adoptedPages.add(p);
        registerLocalTab(session, p, { activate: p === session.page || !session.activeTabId });
      }
    }
  }
  if (session.tabs) {
    for (const [tid, p] of [...session.tabs.entries()]) {
      if (!p || p.isClosed()) session.tabs.delete(tid);
    }
  }
}

function recordBlockedOrigin(session, fromUrl, toUrl, reason) {
  if (!session) return;
  session.blockedOrigins ||= [];
  const entry = {
    from: sanitizeDiagnosticUrl(fromUrl || ''),
    to: sanitizeDiagnosticUrl(toUrl || ''),
    reason: String(reason || 'blocked')
  };
  session.blockedOrigins.push(entry);
  if (session.blockedOrigins.length > 50) session.blockedOrigins.shift();
}

function redirectChainOf(request) {
  const chain = [];
  let cursor = request;
  for (let i = 0; i < 10 && cursor; i++) {
    chain.unshift(sanitizeDiagnosticUrl(cursor.url()));
    cursor = typeof cursor.redirectedFrom === 'function' ? cursor.redirectedFrom() : null;
  }
  return chain;
}

/** Chromium 在 <title> 解析前给出的临时标题（Loading https://…）不是真正的页面标题。 */
const PROVISIONAL_TITLE_RE = /^Loading\s+https?:\/\//i;

function cleanPageTitle(raw) {
  const title = String(raw || '').trim();
  return PROVISIONAL_TITLE_RE.test(title) ? '' : title;
}

/** 诊断只统计当前标签页、且自上次整页导航以来的记录。 */
function scopedDiagnosticEntries(session, list, clear = false) {
  const page = session?.page;
  const since = Number(page?.__pilotDiagSince) || 0;
  const entries = (list || []).filter((entry) => {
    if (entry.page && page && entry.page !== page) return false;
    return !entry.ts || entry.ts >= since;
  });
  if (clear && entries.length) {
    const selected = new Set(entries);
    list.splice(0, list.length, ...list.filter(entry => !selected.has(entry)));
  }
  return entries;
}

export function describeRequest(entry) {
  const url = sanitizeDiagnosticUrl(entry.url).split(/[?#]/, 1)[0].slice(0, 160);
  const status = entry.failure ? sanitizeDiagnosticText(entry.failure).slice(0, 60) : entry.status ?? '等待响应';
  return `${entry.method} ${url} → ${status}`;
}

function sessionDiagnostics(session) {
  if (!session) return { consoleErrors: 0, pageErrors: 0, failedRequests: 0, blockedOrigins: [] };
  const scopedConsole = scopedDiagnosticEntries(session, session.console);
  const consoleErrors = scopedConsole.filter((e) => e.type === 'error').length;
  const pageErrors = scopedConsole.filter((e) => e.type === 'pageerror').length;
  const failedRequests = scopedDiagnosticEntries(session, session.network)
    .filter((e) => e.failure || (e.status && e.status >= 400)).length;
  const blockedOrigins = (session.blockedOrigins || []).map((item) => `${item.to} (${item.reason})`);
  return { consoleErrors, pageErrors, failedRequests, blockedOrigins };
}

/**
 * DENY 和收紧的 frame-ancestors 不能嵌。
 * SAMEORIGIN 先放行标记，由面板按自己的源再判断（同源可以嵌，跨端口不行）。
 */
function framePolicy(headers) {
  const xfo = String(headers['x-frame-options'] || '').toLowerCase();
  const csp = String(headers['content-security-policy'] || '');
  const ancestors = csp.match(/frame-ancestors\s+([^;]+)/i);
  if (ancestors && !ancestors[1].toLowerCase().split(/\s+/).includes('*')) {
    return { embed: false, frameOptions: '' };
  }
  if (/\bdeny\b/.test(xfo)) return { embed: false, frameOptions: 'deny' };
  if (/\bsameorigin\b/.test(xfo)) return { embed: true, frameOptions: 'sameorigin' };
  return { embed: true, frameOptions: '' };
}

function computeHistoryFlags(entries, currentIndex) {
  const list = Array.isArray(entries) ? entries : [];
  const idx = Number(currentIndex);
  if (!Number.isFinite(idx) || idx < 0 || list.length === 0) {
    return { canGoBack: false, canGoForward: false };
  }
  let firstRealIndex = 0;
  if (list.length > 1 && String(list[0]?.url || '') === 'about:blank') {
    firstRealIndex = 1;
  }
  return {
    canGoBack: idx > firstRealIndex,
    canGoForward: idx < list.length - 1
  };
}

function recordFallbackHistory(stack, rawUrl, isHistoryNav = false) {
  const current = stack && Array.isArray(stack.entries) ? { entries: [...stack.entries], index: Number(stack.index ?? -1) } : { entries: [], index: -1 };
  const url = String(rawUrl || '').trim();
  if (!url) return current;
  if (current.entries.length === 0 && url === 'about:blank') return current;
  if (isHistoryNav) {
    const prevIdx = current.index - 1;
    const nextIdx = current.index + 1;
    if (prevIdx >= 0 && current.entries[prevIdx] === url) {
      current.index = prevIdx;
      return current;
    }
    if (nextIdx < current.entries.length && current.entries[nextIdx] === url) {
      current.index = nextIdx;
      return current;
    }
  }
  if (current.entries[current.index] === url) return current;
  const trimmed = current.entries.slice(0, current.index + 1);
  trimmed.push(url);
  if (trimmed.length > 100) trimmed.shift();
  return { entries: trimmed, index: trimmed.length - 1 };
}

function labelsConflict(left, right) {
  const a = String(left || '').replace(/\s+/g, ' ').trim();
  const b = String(right || '').replace(/\s+/g, ' ').trim();
  if (!a || !b || a === b) return false;
  return a.replace(/\s+/g, '') !== b.replace(/\s+/g, '');
}

function refFingerprintDrifted(expected, actual) {
  if (!expected || !actual) return false;
  const conflicts = (left, right) => Boolean(left && right && left !== right);
  if (conflicts(expected.id, actual.id)) return true;
  if (conflicts(expected.testId, actual.testId)) return true;
  if (conflicts(expected.placeholder, actual.placeholder)) return true;
  return conflicts(expected.role, actual.role) || labelsConflict(expected.label, actual.label);
}

function sameLoopbackPort(originA, originB) {
  if (!originA || !originB) return false;
  if (originA === originB) return true;
  try {
    const a = new URL(originA);
    const b = new URL(originB);
    return a.protocol === b.protocol && a.port === b.port && Boolean(loopbackOrigin(originA)) && Boolean(loopbackOrigin(originB));
  } catch {
    return false;
  }
}

function matchMockRoute(routes, url, method) {
  if (!Array.isArray(routes) || routes.length === 0) return null;
  for (let i = routes.length - 1; i >= 0; i--) {
    const rule = routes[i];
    if (rule.method && rule.method !== '*' && rule.method !== method.toUpperCase()) continue;
    if (rule.regex ? rule.regex.test(url) : url.includes(rule.urlPattern)) return rule;
  }
  return null;
}

function jpegSize(base64) {
  try {
    const buf = Buffer.from(String(base64 || ''), 'base64');
    for (let i = 2; i + 9 < buf.length;) {
      if (buf[i] !== 0xFF) return null;
      const marker = buf[i + 1];
      if (marker >= 0xC0 && marker <= 0xCF && marker !== 0xC4 && marker !== 0xC8 && marker !== 0xCC) {
        return { width: buf.readUInt16BE(i + 7), height: buf.readUInt16BE(i + 5) };
      }
      i += 2 + buf.readUInt16BE(i + 2);
    }
  } catch (ignored) {
    // 非法数据按无法判断处理
    void ignored;
  }
  return null;
}

/** 帧宽高比与视口一致（容差 2%）才可直接推给前端；无法解析时放行。 */
function frameMatchesViewport(base64, width, height) {
  const size = jpegSize(base64);
  if (!size || !size.width || !size.height || !width || !height) return true;
  return Math.abs(size.width / size.height - width / height) / (width / height) <= 0.02;
}

function escapeAttrValue(value) {
  return String(value).replace(/\\/g, '\\\\').replace(/"/g, '\\"');
}

function normalizePointerCommand(args = {}) {
  const rawAction = String(args?.action || 'click').trim().toLowerCase();
  const action = ['move', 'wheel', 'contextmenu', 'dblclick', 'click'].includes(rawAction) ? rawAction : 'click';
  const rawButton = String(args?.button || '').trim().toLowerCase();
  let button = 'left';
  if (action === 'contextmenu' || rawButton === 'right') button = 'right';
  else if (rawButton === 'middle') button = 'middle';
  const clickCount = action === 'dblclick' ? 2 : Math.max(1, Math.min(3, Math.round(Number(args?.clickCount) || 1)));
  return {
    action,
    button,
    clickCount,
    x: Math.round(Number(args?.x) || 0),
    y: Math.round(Number(args?.y) || 0),
    deltaX: Number(args?.deltaX) || 0,
    deltaY: Number(args?.deltaY) || 0
  };
}

function itemsToMap(items) {
  if (items instanceof Map) return items;
  const map = new Map();
  if (Array.isArray(items)) {
    for (const item of items) {
      if (!item || !item.key) continue;
      map.set(item.key, {
        line: String(item.line || ''),
        comparable: String(item.comparable ?? item.line ?? '')
      });
    }
    return map;
  }
  if (items && typeof items === 'object') {
    for (const [key, val] of Object.entries(items)) {
      if (!key) continue;
      const line = typeof val === 'string' ? val : String(val?.line || '');
      const comparable = typeof val === 'string'
        ? val.replace(/ \[ref=e\d+\]/, '').replace(/ @\(-?\d+,-?\d+\)/, '')
        : String(val?.comparable ?? line);
      map.set(key, { line, comparable });
    }
  }
  return map;
}

/** 计算两次同 URL 快照之间的结构增量；变化率超过 50% 或无基线时自动回退完整快照。 */
function computeSnapshotDiff(prevItems, currentItems) {
  const prevMap = prevItems instanceof Map ? prevItems : itemsToMap(prevItems);
  const currentMap = currentItems instanceof Map ? currentItems : itemsToMap(currentItems);
  const added = [];
  const removed = [];
  const changed = [];

  for (const [key, entry] of currentMap) {
    const prev = prevMap.get(key);
    if (!prev) {
      added.push(entry.line);
    } else if (prev.comparable !== entry.comparable) {
      changed.push({ before: prev.line, after: entry.line });
    }
  }
  for (const [key, entry] of prevMap) {
    if (!currentMap.has(key)) {
      removed.push(entry.line);
    }
  }

  const changeCount = added.length + removed.length + changed.length;
  if (prevMap.size === 0 && currentMap.size > 0) {
    return { fallback: true, ratio: 1, changeCount, added, removed, changed, currentMap };
  }
  const denom = Math.max(prevMap.size, currentMap.size, 1);
  const ratio = changeCount / denom;
  if (ratio > 0.5) {
    return { fallback: true, ratio, changeCount, added, removed, changed, currentMap };
  }
  const diffLines = [`[增量变化] +${added.length} 新增 / -${removed.length} 移除 / ~${changed.length} 变更`];
  if (changeCount === 0) {
    diffLines.push('（页面可交互元素无变化，当前 ref 已刷新可用）');
  } else {
    for (const line of added) diffLines.push(`+ ${line}`);
    for (const line of removed) diffLines.push(`- ${line}`);
    for (const item of changed) diffLines.push(`~ ${item.after}`);
  }
  return { fallback: false, ratio, changeCount, added, removed, changed, diffLines, currentMap };
}

function readHeadBytes(file, max = 512) {
  const fd = openSync(file, 'r');
  try {
    const buf = Buffer.alloc(max);
    const read = readSync(fd, buf, 0, max, 0);
    return buf.subarray(0, read);
  } finally {
    closeSync(fd);
  }
}

async function elementMissing(error, args) {
  const text = String(error.message || error).split('\n')[0];
  const label = args.ref || args.selector || args.targetText || args.role || '目标元素';
  if (/waiting for locator|Timeout/i.test(text)) {
    return new Error(`找不到可操作的元素（${label}）：${text}。页面可能已变化，请重新 observe 或 snapshot 后再操作。`);
  }
  return error;
}

function healNote(recovered) {
  return recovered ? '（元素重渲染后已自动重定位）' : '';
}

function parseBooleanValue(value) {
  if (typeof value === 'boolean') return value;
  if (typeof value === 'number') return value !== 0;
  if (typeof value === 'string') {
    const normalized = value.trim().toLowerCase();
    if (['false', '0', 'no', 'off', 'unchecked', ''].includes(normalized)) return false;
    return true;
  }
  return Boolean(value);
}

const AGENT_DRIVING_OPS = new Set([
  'navigate', 'new_tab', 'reload', 'back', 'forward', 'click', 'hover', 'fill', 'fill_form', 'type', 'press',
  'paste', 'select', 'check', 'uncheck', 'scroll', 'drag', 'dialog', 'batch', 'script', 'upload', 'download',
  'evaluate', 'cdp', 'fetch', 'task_space', 'switch_tab', 'close_tab', 'resize', 'emulate'
]);

const CONTROL_ONLY_OPS = new Set([
  'mirror-start', 'mirror-stop', 'focus', 'clear-overlay', 'invalidate-refs', 'control-state',
  'stop-control', 'stop', 'stop_tab', 'stop_lane'
]);

function humanTargetHint(request = {}) {
  const candidates = [request.label, request.targetText, request.role];
  for (const raw of candidates) {
    const text = String(raw || '').replace(/\s+/g, ' ').trim();
    if (text && !/^e\d+$/i.test(text)) return text.slice(0, 32);
  }
  if (Number.isFinite(Number(request.x)) && Number.isFinite(Number(request.y))) {
    return `(${Math.round(Number(request.x))}, ${Math.round(Number(request.y))})`;
  }
  return '';
}

function scrollDirectionLabel(dir) {
  switch (String(dir || 'down').toLowerCase()) {
    case 'up': return '向上滚动';
    case 'left': return '向左滚动';
    case 'right': return '向右滚动';
    default: return '向下滚动';
  }
}

function controlStatusLabel(op, request = {}) {
  const target = humanTargetHint(request);
  const suffix = target ? `：${target}` : '';
  switch (op) {
    case 'navigate': return '打开页面';
    case 'new_tab': return '新建标签';
    case 'reload': return '刷新页面';
    case 'back': return '返回上一页';
    case 'forward': return '前进下一页';
    case 'click': return target ? `点击${suffix}` : '点击元素';
    case 'hover': return target ? `查看${suffix}` : '查看元素';
    case 'fill': return target ? `填写${suffix}` : '填写内容';
    case 'fill_form': return `填写表单（${Array.isArray(request.fields) ? request.fields.length : 0} 项）`;
    case 'type': return target ? `输入${suffix}` : '输入文本';
    case 'press': return `按键 ${String(request.key || '')}`.trim();
    case 'select': return target ? `选择${suffix}` : '选择选项';
    case 'check': return target ? `勾选${suffix}` : '勾选选项';
    case 'uncheck': return target ? `取消勾选${suffix}` : '取消勾选';
    case 'scroll': return scrollDirectionLabel(request.direction);
    case 'drag': return target ? `拖拽${suffix}` : '拖拽元素';
    case 'dialog': return '处理弹窗';
    case 'batch': return `批量执行 ${Array.isArray(request.steps) ? request.steps.length : 0} 步`;
    case 'script': return '执行编排脚本';
    case 'paste': return target ? `粘贴${suffix}` : '粘贴内容';
    case 'cdp': return `执行 CDP ${String(request.method || '').slice(0, 32)}`.trim();
    case 'fetch': return '执行页内请求';
    case 'task_space': return `管理任务空间 (${String(request.mode || 'status')})`;
    case 'upload': return target ? `上传文件${suffix}` : '上传文件';
    case 'download': return target ? `下载文件${suffix}` : '下载文件';
    case 'evaluate': return '执行检查脚本';
    case 'switch_tab': return '切换标签';
    case 'close_tab': return '关闭标签';
    case 'resize': return '调整视口';
    case 'emulate': return `切换模拟环境${request.device ? ` ${String(request.device)}` : ''}`.trim();
    default: return '正在自动执行操作';
  }
}

/**
 * 决定是否由 sidecar 在页面 DOM 内绘制受控覆层。
 *
 * <p>无头模式且前端实时镜像画布已接管渲染时（mirror=true & capture!=false），页内 DOM 覆层关闭，
 * 改由前端矢量层以 60fps 原生清晰度绘制光晕、光标、波纹与可点击悬浮停止胶囊，彻底杜绝双重重影并保证录像帧纯净；
 * 有头窗口、桌面原生标签、外部 Chrome CDP 或无镜像测试模式仍保留页内 DOM 覆层。
 */
function shouldRenderPageOverlay(session, headlessDefault = true) {
  if (!session) return true;
  if (session.desktop || session.external) return true;
  const isHeadless = Boolean(session.browser?.__headless ?? headlessDefault);
  if (isHeadless && session.mirror && session.capture !== false) return false;
  return true;
}

function isPointerInterceptError(err) {
  const msg = String(err?.message || err || '');
  return /intercepts pointer events|element is outside of the viewport|not receiving pointer events/i.test(msg);
}

/** 点击被子元素/浮层拦截时，滚动居中并回退交互祖先或强制点击，避免无谓超时。 */
async function clickWithInterceptFallback(locator, clickOpts, current) {
  const baseOpts = { timeout: Math.min(clickOpts.timeout || ACTION_TIMEOUT_MS, 4000), button: clickOpts.button, clickCount: clickOpts.clickCount };
  try {
    await locator.click(clickOpts);
  } catch (err) {
    if (current.controlAborted) throw err;
    if (clickOpts.position) {
      try {
        await locator.click(baseOpts);
        return;
      } catch (centerErr) {
        if (!isPointerInterceptError(centerErr) && !isPointerInterceptError(err)) throw centerErr;
      }
    } else if (!isPointerInterceptError(err)) {
      throw err;
    }
    await locator.evaluate((el) => el.scrollIntoView({ block: 'center', inline: 'center', behavior: 'instant' }))
      .catch(() => false);
    const clickedAncestor = await locator.evaluate((el) => {
      const host = el.closest('button,a,[role="button"],[role="tab"],[role="menuitem"],[role="option"],label');
      if (host && host !== el && typeof host.click === 'function') {
        host.scrollIntoView({ block: 'center', inline: 'center', behavior: 'instant' });
        host.click();
        return true;
      }
      return false;
    }).catch(() => false);
    if (clickedAncestor) return;
    await locator.click({ ...baseOpts, force: true });
  }
}

function sessionBackendMode(session) {
  if (!session) return '';
  if (session.external) return 'external-cdp';
  if (session.desktop) return 'desktop';
  if (session.externalOrigin) return 'isolated';
  return 'local';
}

export {
  ACTION_TIMEOUT_MS, AGENT_DRIVING_OPS, AGENT_OVERLAY_STYLE, CAPTCHA_FRAME_URL_RE, CONTROL_ONLY_OPS,
  CUSTOM_OPTION_SELECTOR, DEFAULT_MIRROR_QUALITY, DEFAULT_MIRROR_WIDTH, DEFAULT_VIEWPORT, DEVICE_VIEWPORTS,
  MAX_AUDIT_ISSUES_PER_CATEGORY, MAX_AUDIT_NODES, MAX_LOG_ENTRIES, MAX_SCREENSHOT_BYTES, MAX_SNAPSHOT_CHARS,
  MAX_SNAPSHOT_NODES, NAVIGATION_TIMEOUT_MS, SENSITIVE_FIELD_KEYWORDS, SENSITIVE_FIELD_PATTERN_SOURCE,
  SENSITIVE_FIELD_SELECTOR, SENSITIVE_MASK_COLOR,
  cleanPageTitle, clickWithInterceptFallback, computeHistoryFlags, computeSnapshotDiff, controlStatusLabel, elementMissing,
  escapeAttrValue, frameMatchesViewport, framePolicy, healNote, isHttpPage, isTopLevelNavigationRequest,
  itemsToMap, jpegSize, matchMockRoute, normalizePointerCommand, parseBooleanValue, pushLimited,
  readHeadBytes, recordBlockedOrigin, recordFallbackHistory, redirectChainOf, refFingerprintDrifted,
  registerLocalTab, safeRequestFrame, sameLoopbackPort, scopedDiagnosticEntries, sensitiveMessage,
  sessionBackendMode, sessionDiagnostics, shouldRenderPageOverlay, syncExternalTabs
};
